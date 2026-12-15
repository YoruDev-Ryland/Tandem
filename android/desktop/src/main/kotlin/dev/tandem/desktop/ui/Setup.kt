package dev.tandem.desktop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.tandem.app.api.ApiException
import dev.tandem.app.api.PROTOCOL_VERSION
import dev.tandem.app.model.ServerInfo
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.ipc.IpcUnavailableException
import dev.tandem.desktop.service.DesktopSettings
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/** Setup step 4's three background choices, all on by default; Task 11's installer acts on them. */
data class SetupChoices(val startAtLogin: Boolean = true, val trayIcon: Boolean = true, val menuEntry: Boolean = true)

/** An emulator found on this PC for setup step 3: [games] is how many save folders it holds. */
data class FoundEmulator(val id: String, val name: String, val folder: String, val games: Int)

/** A refusal made before anything is sent, worded for the screen. */
class InputError(message: String) : Exception(message)

internal const val URL_HELP = "Enter the full address, starting with http:// or https://."

/** The address as stored: trimmed, no trailing slash; null unless it is http(s) with a host. */
internal fun normalizeUrl(raw: String): String? {
    val u = raw.trim().trimEnd('/')
    val rest = when {
        u.startsWith("http://", ignoreCase = true) -> u.substring(7)
        u.startsWith("https://", ignoreCase = true) -> u.substring(8)
        else -> return null
    }
    return if (rest.isEmpty() || rest.startsWith("/") || rest.any { it.isWhitespace() }) null else u
}

// The web sign-in page's copy (the Android app's SIGN_IN_TEXT).
private val SIGN_IN_TEXT = mapOf(
    "invalid_credentials" to "That email or password is not right. Check them and try again.",
    "code_not_found" to "That code was not found. Check it and try again.",
    "code_used" to "That code was already used. Get a new one.",
    "code_expired" to "That code has expired. Get a new one.",
    "invalid_code" to "That code is not valid. Check it and try again.",
    "rate_limited" to "Too many attempts. Wait a minute and try again.",
)

/** What went wrong reaching [url], said plainly. [serverInfo]: the error came from the server-info check. */
internal fun describeSetupError(e: Throwable, url: String, serverInfo: Boolean): String {
    val host = hostOf(url)
    return when (e) {
        is InputError -> e.message.orEmpty()
        is UnknownHostException -> "Can't find $host. Check the address."
        is ConnectException -> "Can't reach $host. Check the address and that the server is running."
        is SocketTimeoutException -> "$host didn't answer in time. Check the address and that the server is running."
        is SSLException -> "The secure connection to $host failed (${e.message}). Check the address, or use http:// on your own network."
        is IOException -> "Can't reach $host (${e.message ?: e.javaClass.simpleName})."
        is SerializationException -> "$host answered, but it isn't a Tandem server."
        is ApiException ->
            if (serverInfo) "$host answered, but it isn't a Tandem server (HTTP ${e.status})."
            else e.code?.let { SIGN_IN_TEXT[it] } ?: "The server refused (${e.code ?: "HTTP ${e.status}"}). Try again."
        else -> "Something went wrong (${e.message ?: e.javaClass.simpleName}). Try again."
    }
}

/** Step 1's answer: who is at [url]. */
data class Found(val url: String, val info: ServerInfo)

/** What signing in gave: the key goes to the service only at Finish. */
data class Credentials(val url: String, val key: String, val deviceId: String, val deviceName: String) {
    override fun toString() = "Credentials(url=$url, key=<hidden>, deviceId=$deviceId, deviceName=$deviceName)"
}

/**
 * First-launch setup, four steps in the window: the server (asks /v1/server-info), pairing with a code or signing in
 * (as platform "linux"), the emulators found here with what the server already holds, and the background choices.
 * Nothing reaches the service until Finish: then [WindowEnv.onFinish] gets the choices (the installer), and the
 * service gets the start-at-login and tray choices as settings, then `setCredentials`. [scope] must outlive the setup
 * screen (the window's), since signing in ends that screen while Finish may still be running.
 */
class SetupModel(
    private val scope: CoroutineScope,
    private val env: WindowEnv,
    private val commands: Commands,
    private val currentSettings: () -> DesktopSettings?,
    /** How long typing pauses before the address is checked. */
    private val checkAfterMillis: Long = 700,
) {
    var step by mutableStateOf(1); private set
    var url by mutableStateOf(""); private set
    var found by mutableStateOf<Found?>(null); private set
    var checking by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set

    var withPassword by mutableStateOf(false); private set
    var code by mutableStateOf(""); private set
    var email by mutableStateOf(""); private set
    var password by mutableStateOf(""); private set
    var name by mutableStateOf(env.deviceName); private set
    var busy by mutableStateOf(false); private set
    var credentials by mutableStateOf<Credentials?>(null); private set

    var emulators by mutableStateOf<List<FoundEmulator>?>(null); private set
    var serverSaves by mutableStateOf<Int?>(null); private set
    var serverSavesFailed by mutableStateOf(false); private set

    var choices by mutableStateOf(SetupChoices()); private set

    private var checkJob: Job? = null

    // ---- step 1 ----

    fun enterUrl(v: String) {
        url = v
        error = null
        val u = normalizeUrl(v)
        if (found?.url != u) found = null
        checkJob?.cancel()
        checking = false
        if (u != null) checkJob = scope.launch { delay(checkAfterMillis); check(u, advance = false) }
    }

    private suspend fun check(u: String, advance: Boolean) {
        checking = true
        try {
            val info = withContext(Dispatchers.IO) { env.anonApi(u).serverInfo() }
            val mine = PROTOCOL_VERSION.toInt()
            if (info.protocol > mine) throw InputError("That server runs a newer Tandem (protocol ${info.protocol}). Update Tandem on this PC first.")
            if (info.protocol < mine) throw InputError("That server runs an older Tandem (protocol ${info.protocol}). Update the server first.")
            found = Found(u, info)
            error = null
            if (credentials?.url != u) credentials = null
            if (advance) step = 2
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            found = null
            error = describeSetupError(e, u, serverInfo = true)
        } finally {
            checking = false
        }
    }

    // ---- step 2 ----

    fun enterCode(v: String) { code = v.filter { it.isLetterOrDigit() }.uppercase().take(8); error = null }
    fun enterEmail(v: String) { email = v; error = null }
    fun enterPassword(v: String) { password = v; error = null }
    fun enterName(v: String) { name = v.take(64) }
    fun usePassword(on: Boolean) { withPassword = on; error = null }

    private fun signIn() {
        val f = found ?: return
        val n = name.trim().ifEmpty { env.deviceName }
        when {
            !withPassword && code.length != 8 -> { error = "Enter all 8 characters of the code."; return }
            withPassword && (email.isBlank() || password.isEmpty()) -> { error = "Enter your email and password."; return }
        }
        busy = true
        error = null
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    val api = env.anonApi(f.url)
                    if (withPassword) api.login(email.trim(), password, n) else api.redeemPairing(code, n)
                }
                credentials = Credentials(f.url, r.deviceKey, r.deviceId, n)
                password = ""
                code = ""
                step = 3
                loadEmulators()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = describeSetupError(e, f.url, serverInfo = false)
            } finally {
                busy = false
            }
        }
    }

    // ---- step 3 ----

    private fun loadEmulators() {
        val cr = credentials ?: return
        emulators = null
        serverSaves = null
        serverSavesFailed = false
        scope.launch {
            emulators = withContext(Dispatchers.IO) { runCatching { env.detect(currentSettings()?.edenFolder) }.getOrDefault(emptyList()) }
        }
        scope.launch {
            try {
                serverSaves = withContext(Dispatchers.IO) { env.keyedApi(cr.url, cr.key).games("eden").count { it.saveItemId != null } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                serverSavesFailed = true
            }
        }
    }

    // ---- step 4 ----

    fun toggle(which: Int) {
        choices = when (which) {
            0 -> choices.copy(startAtLogin = !choices.startAtLogin)
            1 -> choices.copy(trayIcon = !choices.trayIcon)
            else -> choices.copy(menuEntry = !choices.menuEntry)
        }
    }

    private fun finish() {
        val cr = credentials ?: return
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { env.onFinish(choices) }
                // The choices first: once setCredentials lands the service reports signed in and the window leaves
                // setup, so nothing after it may matter.
                currentSettings()?.let {
                    commands.send(IpcRequest.UpdateSettings(it.copy(startAtLogin = choices.startAtLogin, trayIcon = choices.trayIcon)))
                }
                commands.send(IpcRequest.SetCredentials(cr.url, cr.key, cr.deviceName, cr.deviceId))
                env.onSetupDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IpcUnavailableException) {
                error = "Tandem isn't syncing, so this PC couldn't be signed in. Start syncing, then press Finish again."
            } catch (e: Exception) {
                error = "Setting up the background service failed (${e.message ?: e.javaClass.simpleName})."
            } finally {
                busy = false
            }
        }
    }

    // ---- moving ----

    /** The primary action of the step: Next, Pair / Sign in, Next, Finish. */
    fun next() {
        if (busy) return
        when (step) {
            1 -> {
                val u = normalizeUrl(url) ?: run { error = URL_HELP; return }
                if (found?.url == u) { step = 2; return }
                checkJob?.cancel()
                checkJob = scope.launch { check(u, advance = true) }
            }
            2 -> if (credentials != null && credentials?.url == found?.url) step = 3 else signIn()
            3 -> step = 4
            4 -> finish()
        }
    }

    /** Back one step; false on step 1 (the caller leaves setup, if it can). */
    fun back(): Boolean {
        if (busy || step == 1) return false
        error = null
        step -= 1
        return true
    }
}

/**
 * The setup screens. [onCancel] null: first launch, step 1's left action is Quit ([WindowEnv.onQuit]); otherwise
 * Back, which leaves setup (Pair again from a removed PC).
 */
@Composable
fun SetupFlow(
    env: WindowEnv,
    commands: Commands,
    currentSettings: () -> DesktopSettings?,
    onCancel: (() -> Unit)?,
    model: SetupModel? = null,
    /** Where setup's work runs: pass the window's scope, which outlives this screen (see [SetupModel]). */
    scope: CoroutineScope = rememberCoroutineScope(),
) {
    val m = model ?: remember { SetupModel(scope, env, commands, currentSettings) }
    val c = LocalTandem.current
    val first = remember(m.step, m.withPassword) { FocusRequester() }
    val back: () -> Unit = { if (!m.back()) onCancel?.invoke() }

    Page(
        onBack = back,
        initialFocus = first,
        bar = {
            if (m.step == 1 && onCancel == null) BarItem("Quit", env.onQuit, dim = true) else BarItem("Back", back, dim = true)
            BarSpace()
            val primary = when (m.step) {
                2 -> if (m.credentials != null) "Next" else if (m.withPassword) "Sign in" else "Pair"
                4 -> "Finish"
                else -> "Next"
            }
            val primaryFirst = m.step == 3 || (m.step == 2 && m.credentials != null)
            BarItem(primary, m::next, primary = true, focus = if (primaryFirst) first else null)
        },
    ) {
        Column(Modifier.widthIn(max = 420.dp)) {
            T("${m.step} of 4", TandemType.time, c.ink3, Modifier.padding(horizontal = RowInset).padding(bottom = 6.dp))
            when (m.step) {
                1 -> ServerStep(m, first)
                2 -> PairStep(m, first)
                3 -> EmulatorsStep(m, env)
                else -> BackgroundStep(m, first)
            }
            val busyText = when {
                m.checking && m.step == 1 -> "Checking…"
                m.busy && m.step == 2 -> if (m.withPassword) "Signing in…" else "Pairing…"
                m.busy && m.step == 4 -> "Finishing…"
                else -> null
            }
            busyText?.let { Line(it, TandemType.meta, c.ink3, top = 14.dp) }
            m.error?.let { Line(it, TandemType.body, c.fault, top = 14.dp) }
        }
    }
}

@Composable
private fun ServerStep(m: SetupModel, first: FocusRequester) {
    val c = LocalTandem.current
    T("Where is your Tandem server?", TandemType.stepTitle, c.ink, Modifier.padding(horizontal = RowInset))
    Field("Server address", m.url, m::enterUrl, m::next, focus = first, placeholder = "http://192.168.1.10:8080")
    Line("The address your handhelds use.", TandemType.meta, c.ink3, top = 8.dp)
    m.found?.takeIf { m.error == null }?.let { f ->
        T(buildAnnotatedString {
            append("Found: ")
            withStyle(SpanStyle(color = c.ink, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) {
                append(if (f.info.version != null) "Tandem ${f.info.version}" else "Tandem")
            }
            append(", server name ${f.info.name}.")
        }, TandemType.body, c.ink2, Modifier.padding(horizontal = RowInset).padding(top = 18.dp))
    }
}

@Composable
private fun PairStep(m: SetupModel, first: FocusRequester) {
    val c = LocalTandem.current
    val cr = m.credentials
    if (cr != null) {
        T("Pair this PC", TandemType.stepTitle, c.ink, Modifier.padding(horizontal = RowInset))
        Line("Paired with ${m.found?.info?.name ?: hostOf(cr.url)} as ${cr.deviceName}.", TandemType.body, c.ink2, top = 8.dp)
        return
    }
    if (!m.withPassword) {
        T("Pair this PC", TandemType.stepTitle, c.ink, Modifier.padding(horizontal = RowInset))
        Line("In the web UI open Devices › Pair a new device, and type the code it shows.", TandemType.body, c.ink2, top = 8.dp)
        Field("Pairing code", m.code, m::enterCode, m::next, focus = first, style = TandemType.code)
    } else {
        T("Sign in", TandemType.stepTitle, c.ink, Modifier.padding(horizontal = RowInset))
        Line("With the email and password of your Tandem account.", TandemType.body, c.ink2, top = 8.dp)
        Field("Email", m.email, m::enterEmail, m::next, focus = first)
        Field("Password", m.password, m::enterPassword, m::next, secret = true)
    }
    Field("Name for this PC", m.name, m::enterName, m::next)
    ItemRow({ m.usePassword(!m.withPassword) }, rule = false, modifier = Modifier.padding(top = 5.dp)) { ink ->
        T(buildAnnotatedString {
            append("Or ")
            withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) {
                append(if (m.withPassword) "pair with a code" else "sign in with email and password")
            }
            append(" instead.")
        }, TandemType.meta, ink.ink3)
    }
}

@Composable
private fun EmulatorsStep(m: SetupModel, env: WindowEnv) {
    val c = LocalTandem.current
    T("Emulators found", TandemType.stepTitle, c.ink, Modifier.padding(horizontal = RowInset))
    val list = m.emulators
    if (list == null) {
        Line("Looking on this PC…", TandemType.meta, c.ink3, top = 14.dp)
        return
    }
    val eden = list.firstOrNull { it.id == "eden" }
    SectionHead("Sync saves for", top = 20.dp)
    ItemRow(center = true) { ink ->
        CheckBox(eden != null, ink)
        T("Eden", TandemType.rowPrimary, ink.ink, Modifier.weight(1f))
        T(tilde(eden?.folder ?: "${env.home}/.local/share/eden", env.home), TandemType.mono, ink.ink3, maxLines = 1)
    }
    val others = "Not found here: RetroArch, Dolphin and the others aren't supported on Linux yet."
    ItemRow { ink ->
        val what = when {
            eden == null -> "Eden wasn't found. Open Eden once, or choose its folder later in Settings. "
            eden.games == 0 -> "No saves yet; they sync once you play. "
            else -> "${eden.games} ${if (eden.games == 1) "game" else "games"}, profile found. "
        }
        T(what + others, TandemType.meta, ink.ink3, Modifier.weight(1f))
    }
    val local = eden?.games ?: 0
    val n = m.serverSaves
    when {
        m.serverSavesFailed -> Line("Couldn't ask the server what it already holds.", TandemType.meta, c.ink3, top = 20.dp)
        n == null -> Line("Asking the server what it holds…", TandemType.meta, c.ink3, top = 20.dp)
        else -> {
            SectionHead(if (n == 0) "The server has no Eden saves yet" else "The server has $n Eden ${if (n == 1) "save" else "saves"}", top = 20.dp)
            val what = when {
                n > 0 && local == 0 -> "This PC has none yet, so they arrive once Eden is closed. Nothing on this PC is replaced."
                n > 0 -> "Games only on the server arrive once Eden is closed. Where both have a save, you choose in the web UI. Nothing on this PC is replaced."
                local > 0 -> "This PC's $local ${if (local == 1) "save is" else "saves are"} sent to the server."
                else -> "Saves are sent once you play."
            }
            Line(what, TandemType.body, c.ink2)
        }
    }
}

@Composable
private fun BackgroundStep(m: SetupModel, first: FocusRequester) {
    val c = LocalTandem.current
    T("Keep syncing in the background?", TandemType.stepTitle, c.ink, Modifier.padding(horizontal = RowInset))
    val rows = listOf(
        "Start Tandem when I log in" to m.choices.startAtLogin,
        "Show the tray icon" to m.choices.trayIcon,
        "Add Tandem to the app menu" to m.choices.menuEntry,
    )
    rows.forEachIndexed { i, (label, on) ->
        ItemRow({ m.toggle(i) }, focus = if (i == 0) first else null, center = true,
            modifier = if (i == 0) Modifier.padding(top = 16.dp) else Modifier) { ink ->
            CheckBox(on, ink)
            T(label, TandemType.rowPrimary, ink.ink, Modifier.weight(1f))
        }
    }
    Line("Syncing runs as a background service for your user. Closing this window doesn't stop it.", TandemType.meta, c.ink3, top = 12.dp)
}
