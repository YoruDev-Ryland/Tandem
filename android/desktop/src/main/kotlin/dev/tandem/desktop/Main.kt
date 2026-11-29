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
import dev.tandem.desktop.install.Launch
import dev.tandem.desktop.install.ProcessLock
import dev.tandem.desktop.install.Stale
import dev.tandem.desktop.install.UiInstance
import dev.tandem.desktop.install.launchDecision
import dev.tandem.desktop.install.registerInstallHandlers
import dev.tandem.desktop.install.runCommand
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
import dev.tandem.desktop.ui.PortalTheme
import dev.tandem.desktop.ui.TandemWindow
import dev.tandem.desktop.ui.WindowEnv
import dev.tandem.desktop.ui.XdgOpen
import dev.tandem.desktop.ui.runUpgradePrompt
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    data class Usage(val problem: String) : Command
}

fun parseCommand(args: List<String>): Command = when {
    args.isEmpty() -> Command.Ui(tray = false)
    args == listOf("--version") || args == listOf("-v") -> Command.Version
    args == listOf("service") -> Command.Service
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
        is Command.Usage -> { System.err.println("tandem: ${c.problem}\n$USAGE"); exitProcess(2) }
        Command.Service -> {
            val paths = DesktopPaths.fromEnv()
            val code = runBlocking { runService(serviceLock(paths), ::log) { serve(paths, ::log, stop = { exitProcess(0) }) } }
            exitProcess(code)
        }
        is Command.Ui -> ui(c.tray)
    }
}

private fun log(s: String) = System.err.println(s)

private fun serviceLock(paths: DesktopPaths) = File(paths.runtime, "service.lock")

/** `$APPIMAGE`: the AppImage this process runs from, or null (a dev run). */
private fun appImage(): File? = System.getenv("APPIMAGE")?.takeIf { it.startsWith("/") }?.let(::File)?.takeIf { it.isFile }

private fun installer(paths: DesktopPaths) = Installer(paths.home, appImage(), ::runCommand, paths)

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
    val notifier = DbusNotifications(log, onAction = { n -> noticeAction(n, service, installer, log) })
    service = DesktopService(paths, { u, k -> ApiClient(u, k, platform = "linux") }, LinuxFs(), notifier, log = log)
    val server = ipcServerFor(service, paths, log)
    registerInstallHandlers(server, settings = { service.state.value.settings }, update = service::updateSettings,
        installer = installer, scope = this, stop = stop, log = log)
    log("Tandem ${tandemVersion()} service starting")
    try {
        launch(Dispatchers.IO) { service.run() }
        server.run()
    } finally {
        notifier.close()
    }
}

/** A notification's button: Open Tandem starts (or raises) the window; Choose in web UI opens the page. */
private fun noticeAction(n: Notice, service: DesktopService, installer: Installer, log: (String) -> Unit) {
    when (n.action) {
        Notice.Action.ChooseInWeb -> service.state.value.serverUrl?.let { XdgOpen(log).open(it.trimEnd('/') + (n.webPath ?: "")) }
        else -> uiCommand(installer)?.let { runCatching { spawnDetached(it) }.onFailure { log("couldn't open the window (${it.message})") } }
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
    val installer = installer(paths)
    val appImage = appImage()
    val showRequests = MutableStateFlow(0)
    var instance = UiInstance.claim(paths.runtime) { showRequests.update { it + 1 } }
    if (instance == null) {
        // One UI per user: the running one shows its window (an autostart duplicate just leaves).
        if (!trayOnly && !UiInstance.askToShow(paths.runtime)) log("another Tandem window is starting")
        return
    }

    fun handOver(exe: File, tray: Boolean) {
        instance?.close(); instance = null
        spawnDetached(listOf(exe.path, "ui") + if (tray) listOf("--tray") else emptyList())
    }

    when (val d = launchDecision(appImage, installer.installed, installer::installedVersion, tandemVersion())) {
        Launch.OpenInstalled -> { handOver(installer.installed, trayOnly); return }
        is Launch.OfferUpgrade -> {
            var handed = false
            runUpgradePrompt(d.version, installer.installedVersion(), PortalTheme(),
                onUpdate = {
                    try {
                        installer.upgradeFrom(appImage!!)
                        installer.restartService(serviceLock(paths))
                        handOver(installer.installed, false); handed = true
                        null
                    } catch (e: Exception) {
                        "The update failed (${e.message ?: e.javaClass.simpleName}). The installed copy is unchanged."
                    }
                },
                onOpenInstalled = { handOver(installer.installed, false); handed = true })
            if (!handed) instance?.close()
            exitProcess(0)
        }
        Launch.RunHere -> {}
    }

    // Not installed yet: run from this AppImage for setup (or reinstall quietly for a PC that is signed in).
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var firstRunService: Job? = null
    if (!installer.isInstalled()) {
        val signedIn = File(paths.state, "device.key").isFile
        if (signedIn && appImage != null) {
            val s = readJson(File(paths.state, "settings.json"), DesktopSettings.serializer()) ?: DesktopSettings()
            runCatching { installer.install(s.startAtLogin, s.trayIcon, menuEntry = true) }
                .onFailure { log("couldn't reinstall Tandem (${it.message})") }
        } else {
            // A service inside this process until setup's Finish installs the real one.
            firstRunService = scope.launch {
                runService(serviceLock(paths), ::log) { serve(paths, ::log, stop = {}) }
            }
        }
    }

    val client = IpcClient(File(paths.runtime, "ui.sock").toPath(), log = ::log)
    val env = WindowEnv(
        onFinish = { choices ->
            if (appImage == null) { log("not running from an AppImage: nothing installed"); return@WindowEnv }
            val temp = firstRunService
            runBlocking {
                if (temp != null) {
                    // Let the installed service take over: stop ours first (it holds the lock and the socket).
                    temp.cancelAndJoin()
                    firstRunService = null
                    withTimeoutOrNull(5_000) { client.connected.first { !it } }
                }
                withContext(Dispatchers.IO) { installer.install(choices.startAtLogin, choices.trayIcon, choices.menuEntry) }
                withTimeoutOrNull(30_000) { client.connected.first { it } }
                    ?: throw IOException("the background service didn't start")
            }
        },
    )
    // After acting on a mismatch (or being started by one), give the restart two minutes before acting again, so
    // two copies that both disagree with the service can't relaunch each other in a loop.
    var quietUntil = if (System.getenv("TANDEM_RELAUNCHED") == "1") System.currentTimeMillis() + 120_000 else 0L

    application {
        var windowOpen by remember { mutableStateOf(!trayOnly) }
        var toFront by remember { mutableStateOf(0) }
        var trayOn by remember { mutableStateOf(true) }
        val tray = remember { Tray(client, XdgOpen(::log), openWindow = { showRequests.update { it + 1 } }, log = ::log) }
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
        // A protocol mismatch: the older side restarts, once (the window says "Tandem was updated, restarting").
        LaunchedEffect(protocol) {
            val p = protocol ?: return@LaunchedEffect
            if (System.currentTimeMillis() < quietUntil) return@LaunchedEffect
            when (staleSide(p, IPC_PROTOCOL)) {
                Stale.Ui -> if (installer.isInstalled()) {
                    quietUntil = System.currentTimeMillis() + 120_000
                    delay(1_500)
                    instance?.close(); instance = null
                    withContext(Dispatchers.IO) {
                        ProcessBuilder(listOf(installer.installed.path, "ui") + if (windowOpen) emptyList() else listOf("--tray"))
                            .also { it.environment()["TANDEM_RELAUNCHED"] = "1" }
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                    }
                    exitApplication()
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
