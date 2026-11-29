package dev.tandem.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.application
import dev.tandem.app.api.ApiClient
import dev.tandem.desktop.fs.LinuxFs
import dev.tandem.desktop.install.Installer
import dev.tandem.desktop.install.FirstRunService
import dev.tandem.desktop.install.NoticeLauncher
import dev.tandem.desktop.install.UiStart
import dev.tandem.desktop.install.ProcessLock
import dev.tandem.desktop.install.Stale
import dev.tandem.desktop.install.UiInstance
import dev.tandem.desktop.install.UiLog
import dev.tandem.desktop.install.registerInstallHandlers
import dev.tandem.desktop.install.runCommand
import dev.tandem.desktop.install.handsOverAfterSetup
import dev.tandem.desktop.install.spawnDetached
import dev.tandem.desktop.install.staleSide
import dev.tandem.desktop.ipc.IPC_PROTOCOL
import dev.tandem.desktop.ipc.IpcClient
import dev.tandem.desktop.ipc.ipcServerFor
import dev.tandem.desktop.service.DbusNotifications
import dev.tandem.desktop.service.DesktopPaths
import dev.tandem.desktop.service.DesktopService
import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.Notice
import dev.tandem.desktop.service.readJson
import dev.tandem.desktop.ipc.prepareSocketDir
import dev.tandem.desktop.tray.Tray
import dev.tandem.desktop.tray.SniTraySurfaces
import dev.tandem.desktop.ui.PortalTheme
import dev.tandem.desktop.ui.TandemWindow
import dev.tandem.desktop.ui.WindowEnv
import dev.tandem.desktop.ui.XdgOpen
import dev.tandem.desktop.ui.runUpgradePrompt
import dev.tandem.app.update.UpdateStore
import dev.tandem.desktop.update.DesktopUpdater
import dev.tandem.desktop.update.builtInUpdateKey
import dev.tandem.desktop.update.installAndRestart
import dev.tandem.desktop.update.registerUpdateHandler
import dev.tandem.desktop.update.verifyCommand
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** The app's version: the launcher's -Dtandem.version, else the jar manifest's, else "dev". */
fun tandemVersion(): String =
    System.getProperty("tandem.version")?.takeIf { it.isNotBlank() }
        ?: object {}.javaClass.`package`?.implementationVersion
        ?: "dev"

/** The command line: `tandem service` | `tandem ui [--tray]` | no arguments (= ui) | `tandem --version`. */
sealed interface Command {
    data object Service : Command
    data class Ui(val tray: Boolean) : Command
    data object Version : Command
    /** `tandem verify <file> <sig>`: not in the usage text; the release workflow checks its AppImage with it. */
    data class Verify(val file: File, val sig: File) : Command
    data class Usage(val problem: String) : Command
}

fun parseCommand(args: List<String>): Command = when {
    args.isEmpty() -> Command.Ui(tray = false)
    args == listOf("--version") || args == listOf("-v") -> Command.Version
    args == listOf("service") -> Command.Service
    args.size == 3 && args[0] == "verify" -> Command.Verify(File(args[1]), File(args[2]))
    args.first() == "ui" && args.drop(1).all { it == "--tray" } && args.size <= 2 -> Command.Ui(tray = args.size == 2)
    else -> Command.Usage("unknown arguments: ${args.joinToString(" ")}")
}

private const val USAGE = """usage: tandem [ui [--tray] | service | --version]
  ui         the window (the default); --tray starts the tray icon only
  service    the background sync service (systemd runs it)
  --version  print the version"""

fun main(args: Array<String>) {
    when (val c = parseCommand(args.toList())) {
        Command.Version -> println(tandemVersion())
        is Command.Verify -> exitProcess(verifyCommand(c.file, c.sig))
        is Command.Usage -> { System.err.println("tandem: ${c.problem}\n$USAGE"); exitProcess(2) }
        Command.Service -> {
            val paths = DesktopPaths.fromEnv()
            val code = serviceExitCode(::log) {
                runBlocking { runService(serviceLock(paths), ::log) { serve(paths, ::log, stop = { exitProcess(0) }) } }
            }
            exitProcess(code)
        }
        is Command.Ui -> ui(c.tray)
    }
}

/** The window process also writes [uiLog] (opened by [ui]); the service logs to stderr only (the journal has it). */
@Volatile private var uiLog: UiLog? = null

private fun log(s: String) { System.err.println(s); uiLog?.line(s) }

/**
 * The service's exit code from [body]; an exception that escapes it is logged and becomes 1, so the caller exits at
 * once (OkHttp's non-daemon threads would keep the JVM up) and systemd's Restart=on-failure restarts it.
 */
fun serviceExitCode(log: (String) -> Unit, body: () -> Int): Int = try {
    body()
} catch (e: Throwable) {
    log("service failed: ${e.javaClass.simpleName}: ${e.message}")
    1
}

private fun serviceLock(paths: DesktopPaths) = File(paths.runtime, "service.lock")

/** `$APPIMAGE`: the AppImage this process runs from, or null (a dev run). */
private fun appImage(): File? = System.getenv("APPIMAGE")?.takeIf { it.startsWith("/") }?.let(::File)?.takeIf { it.isFile }

private fun installer(paths: DesktopPaths) = Installer(paths.home, appImage(), ::runCommand, paths, log = ::log)

/**
 * One service per user: runs [body] while holding [lockFile]; when another process holds it, logs and returns 0
 * (a second start isn't a failure, so systemd doesn't restart it).
 */
suspend fun runService(lockFile: File, log: (String) -> Unit, body: suspend () -> Unit): Int {
    val lock = try {
        // The runtime folder is the socket's too: 0700, checked.
        lockFile.parentFile?.let { prepareSocketDir(it.toPath()) }
        ProcessLock.tryAcquire(lockFile)
    } catch (e: Exception) {
        log("can't take the service lock $lockFile (${e.message})"); return 1
    }
    if (lock == null) {
        log("another Tandem service is already running for this user (${ProcessLock.holder(lockFile) ?: "?"}); exiting")
        return 0
    }
    return lock.use { body(); 0 }
}

/** The sync service and its socket, until cancelled. [stop] ends it after an uninstall. */
private suspend fun serve(paths: DesktopPaths, log: (String) -> Unit, stop: () -> Unit) = coroutineScope {
    val installer = installer(paths)
    lateinit var service: DesktopService
    val launcher = NoticeLauncher(paths.runtime, log = log)
    // Off the D-Bus thread: systemd-run is waited for.
    val notifier = DbusNotifications(log, onAction = { n -> Thread({ noticeAction(n, service, installer, launcher) }, "tandem-notice-action").start() })
    var built: DesktopService? = null
    // Only an installed Tandem updates itself (setup's in-process service and dev runs don't).
    val updater = if (installer.isInstalled()) DesktopUpdater(
        publicKey = builtInUpdateKey(),
        store = UpdateStore(File(paths.state, "update.json")),
        dir = installer.installed.parentFile,
        appVersion = tandemVersion(),
        // Read before the service exists too (the updater's first note): settings.json then.
        autoUpdate = {
            (built?.state?.value?.settings ?: readJson(File(paths.state, "settings.json"), DesktopSettings.serializer()))
                ?.autoUpdate ?: true
        },
        apply = { f -> installAndRestart(installer, paths.runtime, f, log, exit = { code -> exitProcess(code) }) },
        log = log,
    ) else null
    service = DesktopService(paths, { u, k -> ApiClient(u, k, platform = "linux") }, LinuxFs(), notifier, log = log, updater = updater)
    built = service
    val server = ipcServerFor(service, paths, log)
    registerInstallHandlers(server, settings = { service.state.value.settings }, update = service::updateSettings,
        installer = installer, scope = this, stop = stop, log = log)
    updater?.let { registerUpdateHandler(server, it, this) }
    log("Tandem ${tandemVersion()} service starting")
    try {
        launch(Dispatchers.IO) { service.run() }
        server.run()
    } finally {
        notifier.close()
    }
}

/** A notification's button: Open Tandem raises (or starts) the window; Choose in web UI opens the page. */
private fun noticeAction(n: Notice, service: DesktopService, installer: Installer, launcher: NoticeLauncher) {
    when (n.action) {
        Notice.Action.ChooseInWeb -> service.state.value.serverUrl?.let { launcher.openUrl(it.trimEnd('/') + (n.webPath ?: "")) }
        else -> launcher.openWindow(uiCommand(installer))
    }
}

/** How to start this app's window: the AppImage we run from, else the installed copy; null in a dev run. */
private fun uiCommand(installer: Installer, tray: Boolean = false): List<String>? {
    val exe = appImage() ?: installer.installed.takeIf { it.isFile } ?: return null
    return listOf(exe.path, "ui") + if (tray) listOf("--tray") else emptyList()
}

// ---- the UI ----

private fun ui(trayOnly: Boolean) {
    val paths = DesktopPaths.fromEnv()
    uiLog = UiLog.open(File(paths.state, "ui.log"))
    log("Tandem ${tandemVersion()} window starting${if (trayOnly) " (tray only)" else ""}")
    val installer = installer(paths)
    val appImage = appImage()
    val showRequests = MutableStateFlow(0)
    val relaunchRequests = MutableStateFlow(0)
    val start = UiStart(paths.runtime, installer, appImage, tandemVersion(), serviceLock(paths), log = ::log,
        prompt = { version, installedVersion, update, keep ->
            runUpgradePrompt(version, installedVersion, PortalTheme(), onUpdate = update, onOpenInstalled = keep)
        })
    var instance: UiInstance? = start.start(trayOnly, onRelaunch = { relaunchRequests.update { it + 1 } }, onShow = { showRequests.update { it + 1 } },
        onOpen = { url -> XdgOpen(::log).open(url) })
        ?: exitProcess(0)

    // Not installed yet: run from this AppImage for setup (or reinstall quietly for a PC that is signed in).
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val firstRun = FirstRunService({ scope.launch { runService(serviceLock(paths), ::log) { serve(paths, ::log, stop = {}) } } })
    if (!installer.isInstalled()) {
        val signedIn = File(paths.state, "device.key").isFile
        if (signedIn && appImage != null) {
            val s = readJson(File(paths.state, "settings.json"), DesktopSettings.serializer()) ?: DesktopSettings()
            runCatching { installer.install(s.startAtLogin, s.trayIcon, menuEntry = true) }
                .onSuccess { if (handsOverAfterSetup(appImage, installer.installed)) relaunchRequests.update { it + 1 } }
                .onFailure { log("couldn't reinstall Tandem (${it.message})") }
        } else {
            // A service inside this process until setup's Finish installs the real one.
            firstRun.start()
        }
    }

    val client = IpcClient(File(paths.runtime, "ui.sock").toPath(), log = ::log)
    val env = WindowEnv(
        onFinish = { choices ->
            if (appImage == null) { log("not running from an AppImage: nothing installed"); return@WindowEnv }
            runBlocking {
                firstRun.finish(client.connected) { installer.install(choices.startAtLogin, choices.trayIcon, choices.menuEntry) }
            }
        },
        // Setup ran from the download (often from a terminal): the installed copy takes over the window and tray, so
        // closing that terminal or deleting the download leaves Tandem on screen.
        onSetupDone = { if (handsOverAfterSetup(appImage, installer.installed)) relaunchRequests.update { it + 1 } },
    )
    // After acting on a mismatch (or being started by one), give the restart two minutes before acting again, so
    // two copies that both disagree with the service can't relaunch each other in a loop.
    var quietUntil = if (System.getenv("TANDEM_RELAUNCHED") == "1") System.currentTimeMillis() + 120_000 else 0L

    application {
        var windowOpen by remember { mutableStateOf(!trayOnly) }
        var toFront by remember { mutableStateOf(0) }
        var trayOn by remember { mutableStateOf(true) }
        val tray = remember { Tray(client, XdgOpen(::log), openWindow = { showRequests.update { it + 1 } }, surfaces = SniTraySurfaces(log = ::log), log = ::log) }
        val trayVisible by tray.visible.collectAsState()
        val protocol by client.serverProtocol.collectAsState()

        LaunchedEffect(client) { client.run() }
        if (trayOn) LaunchedEffect(tray) { tray.run() }
        // The tray and later `tandem ui` starts ask on other threads; the flow brings them to this one.
        LaunchedEffect(Unit) { showRequests.collect { if (it > 0) { windowOpen = true; toFront++ } } }
        // Nothing left on screen (window closed, no tray icon): the UI process ends; the service keeps syncing.
        LaunchedEffect(windowOpen, trayVisible, trayOn) {
            if (!windowOpen && (!trayVisible || !trayOn)) { delay(if (trayOn) 5_000 else 0); exitApplication() }
        }
        // Start the installed copy in the same mode and leave (it takes over the single-UI lock).
        suspend fun relaunch() {
            instance?.close(); instance = null
            withContext(Dispatchers.IO) {
                spawnDetached(listOf(installer.installed.path, "ui") + if (windowOpen) emptyList() else listOf("--tray"),
                    env = mapOf("TANDEM_RELAUNCHED" to "1"))
            }
            exitApplication()
        }
        // A newer download upgraded the installed copy: this (older) UI restarts from it.
        LaunchedEffect(Unit) {
            relaunchRequests.collect { if (it > 0 && installer.isInstalled()) { quietUntil = System.currentTimeMillis() + 120_000; relaunch() } }
        }
        // A protocol mismatch: the older side restarts, once (the window says "Tandem was updated, restarting").
        LaunchedEffect(protocol) {
            val p = protocol ?: return@LaunchedEffect
            if (System.currentTimeMillis() < quietUntil) return@LaunchedEffect
            when (staleSide(p, IPC_PROTOCOL)) {
                Stale.Ui -> if (installer.isInstalled()) {
                    quietUntil = System.currentTimeMillis() + 120_000
                    delay(1_500)
                    relaunch()
                }
                Stale.Service -> {
                    quietUntil = System.currentTimeMillis() + 120_000
                    withContext(Dispatchers.IO) { installer.restartService(serviceLock(paths)) }
                }
                null -> {}
            }
        }
        TandemWindow(client, env.copy(onQuit = ::exitApplication, onUninstalled = { trayOn = false }),
            onCloseRequest = { windowOpen = false }, visible = windowOpen, toFront = toFront)
    }
}
