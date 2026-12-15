package dev.tandem.desktop.ui

import dev.tandem.desktop.install.childProcess
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.tandem.app.api.Api
import dev.tandem.app.api.ApiClient
import dev.tandem.app.modules.DeviceSettings
import dev.tandem.app.modules.eden.EdenLayout
import dev.tandem.app.modules.eden.EdenModule
import dev.tandem.desktop.fs.LinuxFs
import dev.tandem.desktop.ipc.IPC_PROTOCOL
import dev.tandem.desktop.ipc.IpcClient
import dev.tandem.desktop.ipc.IpcMessage
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.ipc.IpcUnavailableException
import dev.tandem.desktop.service.DesktopPaths
import dev.tandem.desktop.service.ServiceState
import java.io.File
import java.net.InetAddress
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---- what the window does outside itself (fakes in tests) ----

/** Opens a web page in the user's browser. */
fun interface UrlOpener { fun open(url: String) }

/** Starts the background service; null when it started, else what went wrong. */
fun interface ServiceControl { fun start(): String? }

/** Asks the user for a folder (blocks; called off the UI thread); null when cancelled. */
fun interface FolderPicker { fun pick(initial: String?): String? }

/** Sends a request to the service; throws [IpcUnavailableException] when it can't. */
fun interface Commands {
    suspend fun send(r: IpcRequest)

    /** Sends [r] and returns the service's answer, null when none came. The default only sends. */
    suspend fun call(r: IpcRequest): IpcMessage? { send(r); return null }
}

/** `xdg-open`, for http(s) addresses only; the process starts on Dispatchers.IO, never on the caller's thread. */
class XdgOpen(private val log: (String) -> Unit = {}) : UrlOpener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun open(url: String) {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        scope.launch {
            try {
                childProcess(listOf("xdg-open", url)).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            } catch (e: Exception) {
                log("couldn't open the browser (${e.message})")
            }
        }
    }
}

/** `systemctl --user start tandem`. */
class SystemdService : ServiceControl {
    override fun start(): String? = try {
        val p = childProcess(listOf("systemctl", "--user", "start", "tandem")).redirectErrorStream(true).start()
        if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroy(); "systemctl didn't answer" }
        else if (p.exitValue() == 0) null
        else p.inputStream.bufferedReader().readText().lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: "systemctl exited with ${p.exitValue()}"
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }
}

/** KDE's folder dialog (kdialog), else GNOME's (zenity), else Swing's. */
class DialogFolderPicker : FolderPicker {
    override fun pick(initial: String?): String? {
        val start = initial?.takeIf { File(it).isDirectory } ?: System.getProperty("user.home")
        for (cmd in listOf(
            listOf("kdialog", "--title", "Eden's folder", "--getexistingdirectory", start),
            listOf("zenity", "--file-selection", "--directory", "--title=Eden's folder", "--filename=$start/"),
        )) {
            val p = try { childProcess(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start() } catch (e: Exception) { continue }
            val out = p.inputStream.bufferedReader().readText().trim()
            return if (p.waitFor() == 0 && out.isNotEmpty()) out else null
        }
        var picked: String? = null
        javax.swing.SwingUtilities.invokeAndWait {
            val ch = javax.swing.JFileChooser(start).apply { fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY }
            if (ch.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) picked = ch.selectedFile.path
        }
        return picked
    }
}

/** This PC's hostname, for the default device name. */
fun defaultDeviceName(): String =
    runCatching { File("/etc/hostname").readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        ?: runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() && it != "localhost" }
        ?: "Linux PC"

/** Eden on this PC (the service's own detection), for setup step 3. */
fun detectEden(paths: DesktopPaths, override: String?): List<FoundEmulator> {
    val fs = LinuxFs()
    val m = EdenModule(EdenLayout.Linux(paths.home.path, paths.dataHome.path, paths.configHome.path, override?.takeIf { it.isNotBlank() }))
    val d = m.detect(fs, DeviceSettings(emptyList(), emptyMap())) ?: return emptyList()
    return listOf(FoundEmulator("eden", "Eden", d.dataRoot, runCatching { m.saveItems(fs, d).size }.getOrDefault(0)))
}

/** Everything the window needs from outside; Task 11 builds the real one, tests a fake. */
data class WindowEnv(
    val opener: UrlOpener = XdgOpen(),
    val service: ServiceControl = SystemdService(),
    val picker: FolderPicker = DialogFolderPicker(),
    val theme: SystemTheme = PortalTheme(),
    /** A client with no key (server-info, pairing, sign-in), registering this PC as "linux". */
    val anonApi: (url: String) -> Api = { ApiClient(it, null, platform = "linux") },
    val keyedApi: (url: String, key: String) -> Api = { u, k -> ApiClient(u, k, platform = "linux") },
    /** The emulators on this PC, with Settings' Eden folder override. */
    val detect: (edenFolder: String?) -> List<FoundEmulator> = { detectEden(DesktopPaths.fromEnv(), it) },
    val deviceName: String = defaultDeviceName(),
    val clock: () -> Long = System::currentTimeMillis,
    val zone: ZoneId = ZoneId.systemDefault(),
    val home: String = System.getProperty("user.home").orEmpty(),
    /** Setup's Finish: install the autostart, tray and menu entries (Task 11). May block; runs off the UI thread. */
    val onFinish: (SetupChoices) -> Unit = {},
    /** After Finish signed this PC in: the window may hand over to the installed copy. */
    val onSetupDone: () -> Unit = {},
    /** Setup step 1's Quit, and Close after an uninstall. */
    val onQuit: () -> Unit = {},
    /** Tandem was uninstalled (the window now says where the saves stay): the tray goes. */
    val onUninstalled: () -> Unit = {},
    /** The server's name for the meta line and Settings (server-info); null when it can't be asked. */
    val serverName: suspend (url: String) -> String? = { u -> anonApi(u).serverInfo().name },
)

private enum class Screen { Sheet, Settings }

/**
 * The window's content: setup while this PC isn't signed in (or Pair again after a removal), else the status sheet
 * or Settings. [commands] reach the service; a request that can't be sent shows a red line. [onTitle] hears the
 * window title ("Tandem", "Tandem · Settings").
 */
@Composable
fun WindowContent(
    state: ServiceState?,
    link: Link,
    env: WindowEnv,
    commands: Commands,
    onTitle: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var screen by remember { mutableStateOf(Screen.Sheet) }
    var pairAgain by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var removed by remember { mutableStateOf<String?>(null) }
    var checkNote by remember { mutableStateOf<String?>(null) }
    var checkFault by remember { mutableStateOf(true) }
    val url = state?.serverUrl
    val serverName by produceState<String?>(null, url) {
        value = if (url == null) null else withContext(Dispatchers.IO) { runCatching { env.serverName(url) }.getOrNull() }
    }
    LaunchedEffect(state?.signedIn, state?.revoked) {
        if (state?.signedIn == true && !state.revoked) pairAgain = false
        if (state?.signedIn != true) screen = Screen.Sheet
    }
    LaunchedEffect(state) { problem = null }
    // The updater says more on its own (downloading, installing, why it failed): that replaces Check now's answer.
    LaunchedEffect(state?.update) { checkNote = null }
    val run: (IpcRequest) -> Unit = { r ->
        scope.launch {
            try {
                commands.send(r)
                problem = null
            } catch (e: IpcUnavailableException) {
                problem = "Tandem isn't syncing, so that wasn't done. Start syncing first."
            }
        }
    }
    val uninstall: () -> Unit = {
        scope.launch {
            problem = try {
                when (val r = commands.call(IpcRequest.Uninstall)) {
                    is IpcMessage.Uninstalled -> {
                        removed = removedText(r.kept, env.home)
                        env.onUninstalled()
                        null
                    }
                    is IpcMessage.Error -> "Couldn't uninstall: ${r.message ?: r.code}"
                    else -> "Couldn't uninstall: the service didn't answer"
                }
            } catch (e: IpcUnavailableException) {
                "Tandem isn't syncing, so that wasn't done. Start syncing first."
            }
        }
    }
    val checkUpdate: () -> Unit = {
        checkNote = null
        scope.launch {
            checkFault = true
            checkNote = try {
                when (val r = commands.call(IpcRequest.CheckUpdate)) {
                    is IpcMessage.UpdateCheck -> { checkFault = r.failed; r.text }
                    is IpcMessage.Error -> "Couldn't check: ${r.message ?: r.code}"
                    null -> "Couldn't check: the service didn't answer"
                    else -> null
                }
            } catch (e: IpcUnavailableException) {
                "Couldn't check: Tandem isn't syncing"
            }
        }
    }
    val connected = link == Link.Connected && state != null
    // Setup keeps its first lambda; it must read the settings of the latest state, not the first one's.
    val latest by rememberUpdatedState(state)
    when {
        removed != null -> {
            SideEffect { onTitle("Tandem") }
            RemovedPage(removed!!, onClose = env.onQuit)
        }
        connected && ((!state!!.signedIn && !state.revoked) || pairAgain) -> {
            SideEffect { onTitle("Tandem") }
            SetupFlow(env, commands, currentSettings = { latest?.settings },
                onCancel = if (pairAgain) ({ pairAgain = false }) else null, scope = scope)
        }
        connected && screen == Screen.Settings && state!!.signedIn -> {
            SideEffect { onTitle("Tandem · Settings") }
            SettingsPage(state, serverName, env, run, onBack = { screen = Screen.Sheet }, problem = problem,
                onCheck = checkUpdate, checkNote = checkNote, checkFault = checkFault, onUninstall = uninstall)
        }
        else -> {
            SideEffect { onTitle("Tandem") }
            StatusSheet(state, link, serverName, env, run, onSettings = { screen = Screen.Settings },
                onSetupAgain = { pairAgain = true }, problem = problem)
        }
    }
}

/**
 * Whether [theme] asks for dark, live; dark until it answers. The read and the watch run on Dispatchers.IO (the portal
 * is a session-bus connection: a socket connect and auth), never on the composition thread.
 */
@Composable
fun rememberSystemDark(theme: SystemTheme): State<Boolean> {
    val dark = remember(theme) { mutableStateOf(true) }
    LaunchedEffect(theme) {
        dark.value = withContext(Dispatchers.IO) { theme.isDark() }
        val w = withContext(Dispatchers.IO) { theme.watch { dark.value = it } }
        try { awaitCancellation() } finally { withContext(NonCancellable + Dispatchers.IO) { w.close() } }
    }
    return dark
}

/** "Removed. Your saves stay where Eden keeps them. Tandem's settings and backups are kept in …". */
internal fun removedText(kept: List<String>, home: String): String {
    val where = kept.map { tilde(it, home) }
    val list = when (where.size) {
        0 -> "place"
        1 -> where[0]
        else -> where.dropLast(1).joinToString(", ") + " and " + where.last()
    }
    val saves = "Removed. Your saves stay where Eden keeps them."
    return if (where.isEmpty()) saves else "$saves Tandem's settings and backups are kept in $list."
}

/** After an uninstall: where the saves stay, and Close. */
@Composable
private fun RemovedPage(text: String, onClose: () -> Unit) {
    val c = LocalTandem.current
    val close = remember { androidx.compose.ui.focus.FocusRequester() }
    Page(onBack = onClose, initialFocus = close, bar = {
        BarSpace()
        BarItem("Close", onClose, primary = true, focus = close)
    }) {
        T("Tandem is uninstalled", TandemType.title, c.ink, androidx.compose.ui.Modifier.padding(horizontal = RowInset))
        Line(text, TandemType.body, c.ink2, top = 10.dp)
        Line("This PC stays paired. Remove it in the web UI under Devices.", TandemType.body, c.ink2, top = 6.dp)
    }
}

/** The window's link from the client's flows. */
fun linkOf(connected: Boolean, serverProtocol: Int?): Link = when {
    connected -> Link.Connected
    serverProtocol != null && serverProtocol != IPC_PROTOCOL -> Link.Mismatch
    else -> Link.NotConnected
}

/**
 * The Tandem window, for an `application {}` that also holds the tray (Task 10) and owns [client]'s run loop. The
 * theme follows [WindowEnv.theme] (the XDG portal), live.
 */
@Composable
fun TandemWindow(client: IpcClient, env: WindowEnv, onCloseRequest: () -> Unit, visible: Boolean = true, toFront: Int = 0) {
    val state by client.state.collectAsState()
    val connected by client.connected.collectAsState()
    val protocol by client.serverProtocol.collectAsState()
    val dark by rememberSystemDark(env.theme)
    var title by remember { mutableStateOf("Tandem") }
    val commands = remember(client) {
        object : Commands {
            override suspend fun send(r: IpcRequest) = client.send(r)
            override suspend fun call(r: IpcRequest): IpcMessage? = client.call(r)
        }
    }
    Window(onCloseRequest = onCloseRequest, visible = visible, title = title, icon = rememberAppIcon(),
        state = rememberWindowState(width = 640.dp, height = 720.dp)) {
        // A second `tandem ui` or the tray asked for the window: bring it up.
        LaunchedEffect(toFront) { if (toFront > 0) { window.toFront(); window.requestFocus() } }
        TandemTheme(dark) {
            WindowContent(state, linkOf(connected, protocol), env, commands, onTitle = { title = it })
        }
    }
}

/** A window-only app (no tray): runs [client] and shows the window until it is closed or setup is quit. */
fun windowApp(client: IpcClient, env: WindowEnv = WindowEnv()) = application {
    LaunchedEffect(client) { client.run() }
    TandemWindow(client, env.copy(onQuit = { env.onQuit(); exitApplication() }), onCloseRequest = ::exitApplication)
}
