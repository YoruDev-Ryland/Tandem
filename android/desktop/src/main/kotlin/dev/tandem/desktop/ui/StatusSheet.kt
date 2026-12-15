package dev.tandem.desktop.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.service.ServiceState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How a title reads: ink (all is well), wait (amber: something waits), fault (red: a problem or a choice). */
enum class Tone { Ink, Wait, Fault }

/** The window's link to the service: up, down, or up but speaking another protocol (an update is restarting it). */
enum class Link { Connected, NotConnected, Mismatch }

/**
 * The window's title: the most urgent state, in this order. A null [s] (no state yet) is "Not syncing" as well.
 * The words carry the state; [Tone] only colours them.
 */
fun statusTitle(
    s: ServiceState?,
    link: Link = Link.Connected,
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): Pair<String, Tone> {
    if (link == Link.Mismatch) return "Tandem was updated, restarting" to Tone.Wait
    if (link == Link.NotConnected || s == null) return "Not syncing" to Tone.Fault
    if (s.revoked || !s.signedIn) return "Signed out" to Tone.Fault
    val n = s.needsYou.size
    if (n > 0) return "$n ${if (n == 1) "save" else "saves"} to choose" to Tone.Fault
    val until = s.pausedUntilMillis
    if (until != null && until > now) return "Paused until ${hhmm(until, zone)}" to Tone.Wait
    if (s.waiting.isNotEmpty()) return "Waiting for Eden to close" to Tone.Wait
    if (s.online == false) return "Can't reach the server" to Tone.Wait
    return "Synced" to Tone.Ink
}

private val HHMM = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val DATE = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ENGLISH)
private val DATE_YEAR = DateTimeFormatter.ofPattern("MMM d yyyy, HH:mm", Locale.ENGLISH)

private fun hhmm(ms: Long, zone: ZoneId) = HHMM.format(Instant.ofEpochMilli(ms).atZone(zone))

/** A clock time as the app writes it: "21:14" today, "Yesterday 18:40", "Nov 19, 22:14", a year when not this one. */
fun clockText(ms: Long, now: Long, zone: ZoneId): String {
    val t = Instant.ofEpochMilli(ms).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return when {
        t.toLocalDate() == today -> HHMM.format(t)
        t.toLocalDate() == today.minusDays(1) -> "Yesterday ${HHMM.format(t)}"
        t.year == today.year -> DATE.format(t)
        else -> DATE_YEAR.format(t)
    }
}

/** The meta line's last contact: "checked just now", "checked 2 min ago", then a clock time. */
fun checkedText(ms: Long?, now: Long, zone: ZoneId): String {
    if (ms == null) return "not checked yet"
    val ago = now - ms
    return when {
        ago < 60_000 -> "checked just now"
        ago < 60 * 60_000 -> "checked ${ago / 60_000} min ago"
        else -> "checked " + clockText(ms, now, zone).replaceFirst("Yesterday", "yesterday")
    }
}

/** "/home/me/.local/share/eden" as "~/.local/share/eden". */
internal fun tilde(path: String, home: String): String =
    if (home.isNotEmpty() && (path == home || path.startsWith("$home/"))) "~" + path.removePrefix(home) else path

/** "http://192.168.1.10:8080" as "192.168.1.10:8080". */
internal fun hostOf(url: String): String = url.substringAfter("://").trimEnd('/')

private val RECENT = Regex("^(.+?) (sent to the server|arrived from .+)$")

/**
 * Direction A, one status sheet: the title (the most urgent state), the meta line, then Needs you, Waiting for Eden
 * to close, Recent and Emulators on this PC, each only when it has rows; the bottom bar: Settings, Sync now, Open web
 * UI. [run] sends a request to the service; [problem] is the last request that couldn't be sent.
 */
@Composable
fun StatusSheet(
    state: ServiceState?,
    link: Link,
    serverName: String?,
    env: WindowEnv,
    run: (IpcRequest) -> Unit,
    onSettings: () -> Unit,
    onSetupAgain: () -> Unit,
    problem: String? = null,
) {
    val c = LocalTandem.current
    val scope = rememberCoroutineScope()
    val now = env.clock()
    val (title, tone) = statusTitle(state, link, now, env.zone)
    val first = remember { FocusRequester() }
    var startProblem by remember { mutableStateOf<String?>(null) }
    val connected = link == Link.Connected && state != null
    val url = state?.serverUrl
    val paused = state?.pausedUntilMillis?.let { it > now } == true
    fun open(path: String) { url?.let { env.opener.open(it.trimEnd('/') + path) } }

    val hasFirstRow = when {
        link == Link.NotConnected || (link == Link.Connected && state == null) -> true
        !connected -> false
        state!!.revoked -> true
        else -> state.needsYou.isNotEmpty()
    }

    Page(
        onBack = null,
        initialFocus = if (hasFirstRow) first else null,
        bar = {
            if (connected && !state!!.revoked) {
                BarItem("Settings", onSettings, focus = if (hasFirstRow) null else first)
                if (paused) BarItem("Resume", { run(IpcRequest.Resume) }) else BarItem("Sync now", { run(IpcRequest.SyncNow) })
            }
            BarSpace()
            if (url != null) BarItem("Open web UI ↗", { open("") }, focus = if (hasFirstRow || connected && !state!!.revoked) null else first)
        },
    ) {
        T(title, TandemType.title, when (tone) { Tone.Ink -> c.ink; Tone.Wait -> c.wait; Tone.Fault -> c.fault }, Modifier.padding(horizontal = RowInset))
        val meta = metaLine(state, link, serverName, now, env)
        if (meta != null) {
            T(buildAnnotatedString {
                append(meta.first)
                if (meta.second != null) withStyle(SpanStyle(color = c.ink2)) { append(meta.second!!) }
            }, TandemType.time, c.ink3, Modifier.padding(horizontal = RowInset).padding(top = 6.dp))
        }
        if (problem != null) Line(problem, TandemType.body, c.fault, top = 10.dp)

        when {
            link == Link.Mismatch -> {}
            link == Link.NotConnected || state == null -> {
                Line("Tandem isn't syncing", TandemType.rowPrimary, c.fault, top = 22.dp)
                Line("The background service isn't running, so saves aren't sent or written. Closing this window never stops it.",
                    TandemType.meta, c.ink3, top = 4.dp)
                ItemRow({
                    startProblem = null
                    scope.launch { startProblem = withContext(Dispatchers.IO) { env.service.start() } }
                }, focus = first, modifier = Modifier.padding(top = 12.dp)) { ink ->
                    T("Start syncing", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
                    T("systemctl --user start tandem", TandemType.mono, ink.ink3, Modifier.alignByBaseline())
                }
                startProblem?.let { Line("Couldn't start it: $it", TandemType.body, c.fault, top = 8.dp) }
            }
            state.revoked -> {
                SectionHead("Needs you")
                ItemRow(onSetupAgain, focus = first) { ink ->
                    T("This PC was removed from your account", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
                    T("Pair again", TandemType.action, ink.ink, Modifier.alignByBaseline())
                }
                Line("Nothing syncs until it is paired again. Your saves on this PC stay.", TandemType.meta, c.ink3, top = 8.dp)
            }
            else -> Sections(state, env, now, first, ::open)
        }
    }
}

/** The meta line: "<server> · checked 2 min ago · this PC is " and the PC's name (ink2), or null. */
private fun metaLine(s: ServiceState?, link: Link, serverName: String?, now: Long, env: WindowEnv): Pair<String, String?>? {
    if (link == Link.Mismatch) return "The background service was updated. This window reopens to match it." to null
    if (s == null) return null
    if (link == Link.NotConnected) {
        val server = serverName ?: s.serverUrl?.let(::hostOf) ?: return null
        val name = s.deviceName?.takeIf { it.isNotBlank() }
        return server + (if (name != null) " · this PC is " else "") to name
    }
    if (s.revoked) return (serverName ?: s.serverUrl?.let(::hostOf) ?: "The server") + " removed this PC." to null
    val parts = listOfNotNull(serverName ?: s.serverUrl?.let(::hostOf), checkedText(s.lastCheckMillis, now, env.zone))
    val name = s.deviceName?.takeIf { it.isNotBlank() }
    return parts.joinToString(" · ") + (if (name != null) " · this PC is " else "") to name
}

@Composable
private fun Sections(s: ServiceState, env: WindowEnv, now: Long, first: FocusRequester, open: (String) -> Unit) {
    val c = LocalTandem.current
    if (s.needsYou.isNotEmpty()) {
        SectionHead("Needs you")
        s.needsYou.forEachIndexed { i, n ->
            ItemRow({ open(n.webPath) }, focus = if (i == 0) first else null) { ink ->
                T(n.title, TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline(), maxLines = 1)
                T(if (n.kind == "firstSync") "Choose which saves to keep" else "Two different saves", TandemType.body, ink.ink2, Modifier.alignByBaseline())
                T("Choose ↗", TandemType.action, ink.ink, Modifier.alignByBaseline())
            }
        }
    }
    if (s.waiting.isNotEmpty()) {
        SectionHead("Waiting for Eden to close")
        for (w in s.waiting) ItemRow { ink ->
            T(w.title, TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline(), maxLines = 1)
            val from = w.fromDevice?.takeIf { it.isNotBlank() }?.let { "from $it · " }.orEmpty()
            T(from + clockText(w.sinceMillis, now, env.zone), TandemType.time, ink.ink3, Modifier.alignByBaseline())
            T("Waits", TandemType.action, ink.wait, Modifier.alignByBaseline())
        }
    }
    if (s.recent.isNotEmpty()) {
        SectionHead("Recent")
        for (r in s.recent.take(10)) ItemRow { ink ->
            val m = RECENT.find(r.text)
            T(m?.groupValues?.get(1) ?: r.text, TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline(), maxLines = 1)
            if (m != null) T(m.groupValues[2], TandemType.body, ink.ink2, Modifier.alignByBaseline())
            T(clockText(r.atMillis, now, env.zone), TandemType.time, ink.ink3, Modifier.alignByBaseline())
        }
    }
    if (s.emulators.isNotEmpty()) {
        SectionHead("Emulators on this PC")
        for (e in s.emulators) ItemRow { ink ->
            T(e.name, TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T(tilde(e.folder, env.home), TandemType.mono, ink.ink3, Modifier.alignByBaseline(), maxLines = 1)
            val games = "${e.games} ${if (e.games == 1) "game" else "games"}"
            T(if (e.running) "$games · running" else games, TandemType.meta, ink.ink3, Modifier.alignByBaseline())
        }
    }
    if (s.needsYou.isEmpty() && s.waiting.isEmpty() && s.recent.isEmpty() && s.emulators.isEmpty()) {
        Line("Nothing has synced yet. Eden's saves show up here once it is found.", TandemType.body, c.ink2, top = 22.dp)
    }
}
