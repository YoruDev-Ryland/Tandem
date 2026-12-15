package dev.tandem.desktop.install

import dev.tandem.desktop.service.DesktopPaths
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/** How the service starts: a systemd user unit, or (no working systemd) an autostart entry. */
enum class ServiceMode { Systemd, Autostart }

/** What the service does after an update replaced the installed copy ([Installer.restartSelf]). */
sealed interface SelfRestart {
    /**
     * Running under the unit: exit with [code] (not 0), so the unit's `Restart=on-failure` starts the installed copy
     * after `RestartSec`. No systemctl call, so nothing can fail half way.
     */
    data class ExitForSystemd(val code: Int = EXIT_FOR_RESTART) : SelfRestart
    /** Not under the unit: a starter is waiting for this process to exit; exit 0. */
    data object ExitNow : SelfRestart
    /** No way to bring the new copy up: keep running (the old file stays open, so syncing goes on). */
    data class Stay(val reason: String) : SelfRestart
}

/** EX_TEMPFAIL: an exit that isn't success, so systemd's Restart=on-failure restarts the service. */
const val EXIT_FOR_RESTART = 75

/**
 * Installs Tandem for this user from the AppImage it runs from ([appImage], `$APPIMAGE`), with no root: the copy
 * at `~/.local/share/tandem/Tandem.AppImage`, the systemd user unit, the tray autostart entry, the app-menu entry and
 * the icon. [run] runs a command and returns its exit code (127 when it can't be started); [spawn] starts a
 * long-running process and doesn't wait. Tests pass a temp [home] and fakes for both.
 */
class Installer(
    private val home: File,
    private val appImage: File?,
    private val run: (List<String>) -> Int,
    private val paths: DesktopPaths = DesktopPaths(
        File(home, ".local/state/tandem"), File(home, ".local/share/tandem"), File(home, ".local/state/tandem/run"), home),
    private val spawn: (List<String>) -> Unit = ::spawnDetached,
    /** The version an AppImage says it is (`<file> --version`), null when it can't say. */
    private val versionOf: (File) -> String? = ::appImageVersion,
    /** Where the non-secret settings that should reach the service come from (`TANDEM_UPDATE_REPO`). */
    private val env: Map<String, String> = System.getenv(),
    private val log: (String) -> Unit = {},
    /** Asks the running service to exit over its socket; false when it can't be reached. */
    private val askShutdown: () -> Boolean = { requestShutdown(File(paths.runtime, "ui.sock")) },
    /** Who holds the service lock (ProcessLock.holder). */
    private val holderOf: (File) -> Long? = ProcessLock::holder,
    /** A process's command line, null when it can't be read. */
    private val cmdlineOf: (Long) -> List<String>? = ::procCmdline,
    /** SIGTERM to a process already checked to be a Tandem service. */
    private val signal: (Long) -> Unit = { pid -> ProcessHandle.of(pid).ifPresent { it.destroy() } },
    private val stopWaitMillis: Long = 10_000,
    /** This process's cgroup (/proc/self/cgroup), to tell whether it runs under the unit. */
    private val selfCgroup: () -> String? = { runCatching { File("/proc/self/cgroup").readText() }.getOrNull() },
) {
    private val configHome = paths.configHome
    private val dataHome = paths.dataHome

    val installed = File(dataHome, "tandem/Tandem.AppImage")
    val unit = File(configHome, "systemd/user/tandem.service")
    val trayEntry = File(configHome, "autostart/tandem-tray.desktop")
    val serviceEntry = File(configHome, "autostart/tandem-service.desktop")
    val menuEntry = File(dataHome, "applications/tandem.desktop")
    val icon = File(dataHome, "icons/hicolor/scalable/apps/$ICON_NAME.svg")
    /** Where 0.2.0's pre-release builds put a PNG icon named "tandem"; removed whenever the icon is written. */
    private val oldIcon = File(dataHome, "icons/hicolor/256x256/apps/tandem.png")

    /** True once [install] has put the AppImage in place. */
    fun isInstalled(): Boolean = installed.isFile

    /** The installed copy's version; null when nothing is installed or it can't say. */
    fun installedVersion(): String? = if (isInstalled()) versionOf(installed) else null

    /**
     * Installs, or repairs, everything; running it again leaves one of each. Ends with the service started from the
     * installed copy (enabled at login when [startAtLogin]).
     */
    fun install(startAtLogin: Boolean, tray: Boolean, menuEntry: Boolean): ServiceMode {
        val from = appImage ?: throw IOException("Tandem isn't running from its AppImage, so there's nothing to install")
        copyIn(from)
        writeAtomic(icon, appIconSvg())
        Files.deleteIfExists(oldIcon.toPath())
        writeOrRemove(this.menuEntry, menuEntry) { desktopEntry("ui") }
        writeOrRemove(trayEntry, tray) { desktopEntry("ui --tray", autostart = true) }
        return startService(startAtLogin)
    }

    /**
     * Replaces the installed copy with [newer] in one step (a running copy keeps its old file) and refreshes what
     * exists. [move]: [newer] is already in the installed copy's folder (the updater's checked download), so it is
     * renamed into place rather than copied.
     */
    fun upgradeFrom(newer: File, move: Boolean = false) {
        if (move) moveIn(newer) else copyIn(newer)
        writeAtomic(icon, appIconSvg())
        Files.deleteIfExists(oldIcon.toPath())
        if (menuEntry.exists()) writeAtomic(menuEntry, desktopEntry("ui").toByteArray())
        if (trayEntry.exists()) writeAtomic(trayEntry, desktopEntry("ui --tray", autostart = true).toByteArray())
        if (serviceEntry.exists()) writeAtomic(serviceEntry, desktopEntry("service", autostart = true).toByteArray())
        if (unit.exists()) {
            writeAtomic(unit, unitText().toByteArray())
            systemctl("daemon-reload")
        }
    }

    /**
     * Restarts the service on the installed copy: systemd's restart; else asks the running one to exit (a shutdown
     * request on its socket), and only if it is still there signals the lock's holder, and only when that is a Tandem
     * service and not this process. Then starts the installed one. False when the old one couldn't be stopped.
     */
    fun restartService(serviceLock: File): Boolean {
        if (unit.exists() && systemctl("restart", "tandem")) return true
        if (holderOf(serviceLock) != null) {
            if (askShutdown()) awaitFree(serviceLock)
            val pid = holderOf(serviceLock)
            if (pid != null) {
                val cmd = cmdlineOf(pid)
                if (pid == ProcessHandle.current().pid() || cmd == null || !isTandemService(cmd, installed)) {
                    log("not stopping pid $pid: it isn't a Tandem service (${cmd?.firstOrNull() ?: "unknown"})")
                    return false
                }
                signal(pid)
                awaitFree(serviceLock)
                if (holderOf(serviceLock) != null) { log("the old Tandem service (pid $pid) didn't stop"); return false }
            }
        }
        if (isInstalled()) spawn(listOf(installed.path, "service"))
        return true
    }

    /**
     * How the service restarts itself on the installed copy after an update; the caller acts on the answer.
     * - Under the unit (this process in tandem.service's cgroup): [SelfRestart.ExitForSystemd].
     *   No systemctl: a starter would die with the unit's cgroup, and exit 0 would leave the unit stopped.
     * - Otherwise: a small shell that waits for this process to exit, then starts the installed service
     *   ([SelfRestart.ExitNow]).
     * - When neither can work: [SelfRestart.Stay].
     */
    fun restartSelf(): SelfRestart {
        if (!isInstalled()) return SelfRestart.Stay("Tandem isn't installed")
        if (unit.exists() && underUnit()) return SelfRestart.ExitForSystemd()
        val pid = ProcessHandle.current().pid()
        return try {
            spawn(listOf("/bin/sh", "-c", "while kill -0 $pid 2>/dev/null; do sleep 0.2; done; exec \"\$0\" service", installed.path))
            SelfRestart.ExitNow
        } catch (e: Exception) {
            SelfRestart.Stay("the new service couldn't be started (${e.message ?: e.javaClass.simpleName})")
        }
    }

    /**
     * By the cgroup only: $INVOCATION_ID is inherited (Plasma starts autostart apps as transient services, so the tray
     * and what it starts have one), and a service started that way would exit for a restart nobody makes.
     */
    private fun underUnit(): Boolean = selfCgroup()?.lineSequence()?.any { it.trimEnd().endsWith("/tandem.service") } == true

    private fun awaitFree(lock: File) {
        val end = System.currentTimeMillis() + stopWaitMillis
        while (holderOf(lock) != null && System.currentTimeMillis() < end) Thread.sleep(50)
    }

    /** Settings' Start at login. The service keeps running now either way. */
    fun setStartAtLogin(on: Boolean): Boolean {
        if (!isInstalled()) return true
        if (unit.exists()) return systemctl(if (on) "enable" else "disable", "tandem")
        writeOrRemove(serviceEntry, on) { desktopEntry("service", autostart = true) }
        return true
    }

    /** Settings' Tray icon: whether the tray starts at login. */
    fun setTrayAutostart(on: Boolean) {
        if (!isInstalled()) return
        writeOrRemove(trayEntry, on) { desktopEntry("ui --tray", autostart = true) }
    }

    /**
     * Removes the unit, the entries, the icon, the installed copy, the updater's downloads and update.json, and the
     * sync cache; keeps state (state.json, device.key) and backups and returns where they are. [stopNow] false (the service uninstalling itself) only disables the unit: the caller stops it once its
     * reply is out.
     */
    fun uninstall(stopNow: Boolean = true): List<File> {
        val hadUnit = unit.exists()
        if (hadUnit) {
            if (stopNow) systemctl("disable", "--now", "tandem") else systemctl("disable", "tandem")
        }
        for (f in listOf(unit, trayEntry, serviceEntry, menuEntry, icon, oldIcon, installed)) Files.deleteIfExists(f.toPath())
        // The updater's downloads and notes, and the sync cache: Tandem's own, nothing a user keeps.
        installed.parentFile.listFiles()?.filter { it.name.startsWith(".tandem-update-") }?.forEach { it.delete() }
        Files.deleteIfExists(File(paths.state, "update.json").toPath())
        File(paths.data, "cache").deleteRecursively()
        if (hadUnit) systemctl("daemon-reload")
        return listOf(paths.state, File(paths.data, "backups"))
    }

    // ---- the parts ----

    private fun startService(startAtLogin: Boolean): ServiceMode {
        writeAtomic(unit, unitText().toByteArray())
        val ok = systemctl("daemon-reload") && if (startAtLogin) systemctl("enable", "--now", "tandem")
            else systemctl("disable", "tandem") && systemctl("start", "tandem")
        if (ok) {
            Files.deleteIfExists(serviceEntry.toPath())
            return ServiceMode.Systemd
        }
        // No working systemd: start at login through the desktop's autostart, and start it now ourselves.
        Files.deleteIfExists(unit.toPath())
        writeOrRemove(serviceEntry, startAtLogin) { desktopEntry("service", autostart = true) }
        spawn(listOf(installed.path, "service"))
        return ServiceMode.Autostart
    }

    private fun systemctl(vararg args: String): Boolean {
        val cmd = listOf("systemctl", "--user") + args
        val code = run(cmd)
        if (code != 0) log("${cmd.joinToString(" ")} failed (exit $code)")
        return code == 0
    }

    private fun copyIn(from: File) {
        if (installed.exists() && Files.isSameFile(from.toPath(), installed.toPath())) return
        installed.parentFile.mkdirs()
        val tmp = Files.createTempFile(installed.parentFile.toPath(), ".Tandem.AppImage.", ".part")
        try {
            Files.copy(from.toPath(), tmp, StandardCopyOption.REPLACE_EXISTING)
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.move(tmp, installed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun moveIn(from: File) {
        installed.parentFile.mkdirs()
        Files.setPosixFilePermissions(from.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.move(from.toPath(), installed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun writeOrRemove(f: File, want: Boolean, text: () -> String) {
        if (want) writeAtomic(f, text().toByteArray()) else Files.deleteIfExists(f.toPath())
    }

    private fun unitText(): String = buildString {
        append("[Unit]\n")
        append("Description=Tandem save sync\n")
        append("Documentation=https://github.com/YoruDev-Ryland/Tandem\n\n")
        append("[Service]\n")
        append("Type=simple\n")
        append("ExecStart=${systemdArg(installed.path)} service\n")
        append("Restart=on-failure\n")
        append("RestartSec=5\n")
        // An update's restart (exit 75) is no failure, and is always restarted.
        append("SuccessExitStatus=$EXIT_FOR_RESTART\n")
        append("RestartForceExitStatus=$EXIT_FOR_RESTART\n")
        updateRepo()?.let { append("Environment=TANDEM_UPDATE_REPO=$it\n") }
        for ((name, v) in xdgOverrides()) append("Environment=$name=$v\n")
        append("\n[Install]\n")
        append("WantedBy=default.target\n")
    }

    /**
     * The XDG folders set to something other than their default when installing, so the service uses the same
     * folders as the UI. Only plain absolute paths (they go into the unit as is); others are left out.
     */
    private fun xdgOverrides(): List<Pair<String, String>> = listOf(
        "XDG_DATA_HOME" to File(home, ".local/share"),
        "XDG_CONFIG_HOME" to File(home, ".config"),
        "XDG_STATE_HOME" to File(home, ".local/state"),
    ).mapNotNull { (name, default) ->
        val v = env[name]?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        if (!PLAIN_PATH.matches(v) || File(v) == default) null else name to v
    }

    /** The update-repo override, only when it is a plain owner/name (it goes into the unit as is). */
    private fun updateRepo(): String? = env["TANDEM_UPDATE_REPO"]?.takeIf { REPO.matches(it) }

    private fun desktopEntry(args: String, autostart: Boolean = false): String = buildString {
        append("[Desktop Entry]\n")
        append("Type=Application\n")
        append("Name=Tandem\n")
        append("Comment=Sync emulator saves\n")
        append("Exec=${desktopExecArg(installed.path)} $args\n")
        append("Icon=$ICON_NAME\n")
        append("Categories=Utility;Game;\n")
        append("Terminal=false\n")
        if (autostart) append("NoDisplay=true\nX-GNOME-Autostart-enabled=true\n")
    }

    private companion object {
        val REPO = Regex("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}")
        val PLAIN_PATH = Regex("/[A-Za-z0-9_.@+/-]{0,500}")
    }
}

/**
 * Whether [cmdline] is a Tandem service: its last argument is `service`, and it is the installed AppImage, the
 * AppImage's launcher (named Tandem) or the app's main class on a JVM.
 */
internal fun isTandemService(cmdline: List<String>, installed: File): Boolean {
    if (cmdline.size < 2 || cmdline.last() != "service") return false
    val exe = cmdline.first()
    return exe == installed.path || File(exe).name in setOf("Tandem", "tandem", "Tandem.AppImage") ||
        "dev.tandem.desktop.MainKt" in cmdline
}

/** /proc/<pid>/cmdline as arguments; null when it can't be read (gone, or another user's). */
fun procCmdline(pid: Long): List<String>? = runCatching {
    String(Files.readAllBytes(File("/proc/$pid/cmdline").toPath())).split('\u0000').dropLastWhile { it.isEmpty() }
}.getOrNull()?.takeIf { it.isNotEmpty() }

/** Sends a shutdown request to the service on [socket]; false when nothing listens. */
fun requestShutdown(socket: File): Boolean = try {
    java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX).use {
        it.connect(java.net.UnixDomainSocketAddress.of(socket.toPath()))
        it.write(java.nio.ByteBuffer.wrap(dev.tandem.desktop.ipc.encodeLine(dev.tandem.desktop.ipc.IpcRequest.Shutdown).toByteArray()))
    }
    true
} catch (e: IOException) {
    false
}

/** [path] as one argument of a systemd command line: quoted when it holds spaces or quotes; `%` doubled. */
internal fun systemdArg(path: String): String {
    val p = path.replace("%", "%%")
    if (p.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' }) return p
    return "\"" + p.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

/** [path] as one argument of a desktop entry's Exec (the Desktop Entry spec's quoting, then its string escapes). */
internal fun desktopExecArg(path: String): String {
    val p = path.replace("%", "%%")
    val plain = p.none { it.isWhitespace() || it in "\"'\\><~|&;\$*?#()`" }
    val quoted = if (plain) p else "\"" + p.replace(Regex("[\"`$\\\\]")) { "\\" + it.value } + "\""
    // A desktop entry string value escapes backslashes once more.
    return quoted.replace("\\", "\\\\")
}

/** Writes [f] through a temp file in its folder and a rename, so it is never half written. */
internal fun writeAtomic(f: File, bytes: ByteArray) {
    f.parentFile.mkdirs()
    val tmp = Files.createTempFile(f.parentFile.toPath(), ".${f.name}.", ".part")
    try {
        Files.write(tmp, bytes)
        Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r--r--"))
        Files.move(tmp, f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(tmp)
    }
}

/**
 * The app icon's name: reverse-DNS, because some icon themes ship a "tandem" icon (another app's) that would win over
 * ours in the hicolor fallback.
 */
const val ICON_NAME = "dev.tandem.Tandem"

/** The app icon: the Tandem mark (a filled block beside an outlined one), as on Android and the web. */
fun appIconSvg(): ByteArray = Installer::class.java.getResourceAsStream("/tandem.svg")!!.use { it.readBytes() }

/** Runs [cmd], output discarded; its exit code, or 127 when it can't be started or doesn't finish in 60 s. */
fun runCommand(cmd: List<String>): Int = try {
    val p = childProcess(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    if (p.waitFor(60, TimeUnit.SECONDS)) p.exitValue() else { p.destroy(); 127 }
} catch (e: IOException) {
    127
}

/** Starts [cmd] and leaves it running on its own (it outlives this process and the terminal it was started from). */
fun spawnDetached(cmd: List<String>, env: Map<String, String> = emptyMap()) {
    childProcess(detachedCommand(cmd, hasSetsid)).also { it.environment().putAll(env) }.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null"))).start()
}

/** `<file> --version`'s answer ("0.1.4"), or null. */
fun appImageVersion(file: File): String? = try {
    val p = childProcess(listOf(file.path, "--version")).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val out = java.util.concurrent.CompletableFuture.supplyAsync { p.inputStream.bufferedReader().readText() }
    if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); null }
    else if (p.exitValue() != 0) null
    else runCatching { out.get(5, TimeUnit.SECONDS) }.getOrNull().orEmpty().lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.removePrefix("Tandem ")?.trim()?.takeIf { it.isNotEmpty() }
} catch (e: IOException) {
    null
}

/** True when setup ran from a copy other than the installed one (a download): the installed copy takes over. */
fun handsOverAfterSetup(running: File?, installed: File): Boolean =
    running != null && runCatching { running.canonicalFile != installed.canonicalFile }.getOrDefault(running != installed)

/** [cmd] started outside this process's session, so closing the terminal it was started from doesn't end it. */
fun detachedCommand(cmd: List<String>, hasSetsid: Boolean): List<String> =
    if (hasSetsid) listOf("setsid", "-f") + cmd else listOf("nohup") + cmd

private val hasSetsid by lazy {
    (System.getenv("PATH") ?: "/usr/bin:/bin").split(':').any { File(it, "setsid").canExecute() }
}
