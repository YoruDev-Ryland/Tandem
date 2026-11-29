package dev.tandem.desktop.tray

import dev.tandem.desktop.ipc.IPC_PROTOCOL
import dev.tandem.desktop.ipc.IpcClient
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.service.ServiceState
import dev.tandem.desktop.ui.Commands
import dev.tandem.desktop.ui.Link
import dev.tandem.desktop.ui.Tone
import dev.tandem.desktop.ui.UrlOpener
import dev.tandem.desktop.ui.checkedText
import dev.tandem.desktop.ui.linkOf
import dev.tandem.desktop.ui.statusTitle
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a tray menu item does. */
enum class TrayAction { OpenWindow, OpenWebUi, SyncNow, Pause, Resume, HideTray }

sealed interface TrayItem {
    /** [note] is a quiet line under the item ("Syncing keeps running without it."). */
    data class Action(val action: TrayAction, val label: String, val enabled: Boolean = true, val note: String? = null) : TrayItem
    data object Separator : TrayItem
}

/** The tray at one moment: its icon, the menu's status line and the line under it, then the menu items in order. */
data class TrayModel(val icon: TrayIcon, val statusLine: String, val subLine: String, val items: List<TrayItem>)

const val PAUSE_MILLIS = 3_600_000L

/**
 * The tray for [s]. The status line is the window's title ([statusTitle]), so the two always say the same thing;
 * the icon follows it: ink = synced, amber = waiting, red = needs you or a problem, outlined = paused or signed out.
 */
fun trayModel(
    s: ServiceState?,
    connected: Boolean,
    serverProtocol: Int? = if (connected) IPC_PROTOCOL else null,
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): TrayModel {
    val link = linkOf(connected, serverProtocol)
    val (title, tone) = statusTitle(s, link, now, zone)
    val up = link == Link.Connected && s != null
    val signedIn = s != null && s.signedIn && !s.revoked
    val paused = s?.pausedUntilMillis?.let { it > now } == true

    val icon = when {
        up && !signedIn -> TrayIcon.Off
        up && paused && s!!.needsYou.isEmpty() -> TrayIcon.Off
        tone == Tone.Fault -> TrayIcon.Fault
        tone == Tone.Wait -> TrayIcon.Waiting
        else -> TrayIcon.Synced
    }

    val sub = when {
        link == Link.Mismatch -> "Back in a moment"
        !up -> "The background service isn't running"
        s!!.revoked -> "This PC was removed from your account"
        !s.signedIn -> "Open Tandem to sign in"
        else -> buildList {
            val waiting = s.waiting.size
            if (waiting > 0 && !paused) {
                if (s.needsYou.isNotEmpty()) add("$waiting waiting for Eden")
                else add("$waiting ${if (waiting == 1) "save" else "saves"}")
            }
            add(checkedText(s.lastCheckMillis, now, zone))
        }.joinToString(" · ")
    }

    val canSync = up && signedIn
    val items = listOf(
        TrayItem.Action(TrayAction.OpenWindow, "Open Tandem"),
        TrayItem.Action(TrayAction.OpenWebUi, "Open web UI", enabled = s?.serverUrl != null),
        TrayItem.Action(TrayAction.SyncNow, "Sync now", enabled = canSync),
        if (paused) TrayItem.Action(TrayAction.Resume, "Resume syncing", enabled = canSync)
        else TrayItem.Action(TrayAction.Pause, "Pause syncing for 1 hour", enabled = canSync),
        TrayItem.Separator,
        TrayItem.Action(TrayAction.HideTray, "Hide tray icon", note = "Syncing keeps running without it."),
    )
    return TrayModel(icon, title, sub, items)
}

/**
 * Carries out a menu item. [perform] returns at once: the work runs in [scope] (the tray's, on IO), so a click never
 * holds up the D-Bus thread it arrives on. [openWindow] is called from that scope, not the UI thread.
 */
class TrayController(
    private val commands: Commands,
    private val opener: UrlOpener,
    private val openWindow: () -> Unit,
    private val scope: CoroutineScope,
    private val onHide: () -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val jobs = CopyOnWriteArrayList<Job>()

    fun perform(action: TrayAction, s: ServiceState?) {
        val job = scope.launch {
            when (action) {
                TrayAction.OpenWindow -> safely { openWindow() }
                TrayAction.OpenWebUi -> s?.serverUrl?.let { url -> safely { opener.open(url) } }
                TrayAction.SyncNow -> send(IpcRequest.SyncNow)
                TrayAction.Pause -> send(IpcRequest.Pause(PAUSE_MILLIS))
                TrayAction.Resume -> send(IpcRequest.Resume)
                TrayAction.HideTray -> {
                    // The setting first, so the next login starts without the icon; the icon goes either way.
                    if (s != null) send(IpcRequest.UpdateSettings(s.settings.copy(trayIcon = false)))
                    onHide()
                }
            }
        }
        jobs += job
        job.invokeOnCompletion { jobs -= job }
    }

    /** Waits for the actions started so far (tests). */
    suspend fun join() { for (j in jobs.toList()) j.join() }

    private suspend fun send(r: IpcRequest) {
        try {
            commands.send(r)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("tray: couldn't send ${r::class.simpleName} (${e.message})")
        }
    }

    private inline fun safely(f: () -> Unit) {
        try { f() } catch (e: Exception) { log("tray: ${e.message}") }
    }
}

/** What shows the tray: the StatusNotifierItem on the session bus, or a fake in tests. */
interface TraySurface : AutoCloseable {
    /** Shows [model]; the first call puts the icon up. */
    fun update(model: TrayModel)
    /** Takes the icon down. */
    override fun close()
}

fun interface TraySurfaces {
    /**
     * A new tray (blocking; called on IO). [onAction] hears menu clicks, [onActivate] a left click on the icon, both
     * on the D-Bus thread. Null when there is nowhere to show one (no session bus).
     */
    fun open(onAction: (TrayAction) -> Unit, onActivate: () -> Unit): TraySurface?
}

/**
 * The tray icon and menu for one UI process. [run] keeps it in step with the service until cancelled: shown while
 * Settings › Tray icon is on, gone after "Hide tray icon" (and back if the setting is turned on again). Cancelling
 * [run] takes the icon down.
 */
class Tray(
    private val state: StateFlow<ServiceState?>,
    private val connected: StateFlow<Boolean>,
    private val serverProtocol: StateFlow<Int?>,
    private val commands: Commands,
    private val opener: UrlOpener,
    private val openWindow: () -> Unit,
    private val surfaces: TraySurfaces = SniTraySurfaces(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val io: CoroutineContext = Dispatchers.IO,
    private val log: (String) -> Unit = ::println,
    /** How long to wait for the service's first state before showing an icon without it. */
    private val graceMillis: Long = 2_000,
) {
    /** For the tray and window of one [IpcClient]. */
    constructor(
        client: IpcClient,
        opener: UrlOpener,
        openWindow: () -> Unit,
        surfaces: TraySurfaces = SniTraySurfaces(),
        log: (String) -> Unit = ::println,
    ) : this(client.state, client.connected, client.serverProtocol, Commands(client::send), opener, openWindow,
        surfaces, log = log)

    private val hiddenHere = MutableStateFlow(false)
    private val visibleFlow = MutableStateFlow(false)

    /** Whether the icon is up (or wanted up, when no tray host is there to show it). */
    val visible: StateFlow<Boolean> get() = visibleFlow

    suspend fun run(): Nothing = withContext(io) {
        coroutineScope {
            val controller = TrayController(commands, opener, openWindow, this, onHide = { hiddenHere.value = true }, log)
            // Once the service has the setting off, the setting carries it; turning it back on shows the icon.
            launch { state.collect { if (it?.settings?.trayIcon == false) hiddenHere.value = false } }
            val settled = MutableStateFlow(false)
            launch { delay(graceMillis); settled.value = true }
            val tick = flow { while (true) { emit(Unit); delay(30_000) } }

            var surface: TraySurface? = null
            var shown: TrayModel? = null
            var noHost = false
            try {
                combine(state, connected, serverProtocol, combine(hiddenHere, settled, ::Pair), tick) { s, c, p, (hidden, ok), _ ->
                    Triple(s, trayModel(s, c, p, clock(), zone), !hidden && s?.settings?.trayIcon != false && (ok || s != null))
                }.collect { (_, model, show) ->
                    visibleFlow.value = show
                    if (!show) {
                        surface?.close()
                        surface = null
                        shown = null
                        return@collect
                    }
                    if (surface == null && !noHost) {
                        surface = surfaces.open(
                            onAction = { a -> controller.perform(a, state.value) },
                            onActivate = { controller.perform(TrayAction.OpenWindow, state.value) },
                        )
                        if (surface == null) { noHost = true; log("tray: running without a tray icon") }
                    }
                    if (model != shown) {
                        surface?.update(model)
                        shown = model
                    }
                }
            } finally {
                surface?.close()
            }
            awaitCancellation()
        }
    }
}
