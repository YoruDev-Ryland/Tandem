package dev.tandem.desktop.update

import dev.tandem.app.service.SyncActivity
import dev.tandem.app.service.installBlocker
import dev.tandem.app.update.CheckSchedule
import dev.tandem.app.update.Decision
import dev.tandem.app.update.ReadyApk
import dev.tandem.app.update.Release
import dev.tandem.app.update.ReleaseAsset
import dev.tandem.app.update.ReleaseParse
import dev.tandem.app.update.ReleaseTag
import dev.tandem.app.update.UpdateData
import dev.tandem.app.update.UpdateStore
import dev.tandem.app.update.decide
import dev.tandem.app.update.parseRelease
import dev.tandem.app.update.parseSha256
import dev.tandem.desktop.install.Installer
import dev.tandem.desktop.install.SelfRestart
import dev.tandem.desktop.install.UiInstance
import dev.tandem.desktop.install.appImageVersion
import dev.tandem.desktop.ipc.IpcMessage
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.ipc.IpcServer
import dev.tandem.desktop.service.UpdateNote
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** The Linux release assets: the AppImage, its checksum (`sha256sum` form) and its raw Ed25519 signature. */
const val APPIMAGE_ASSET = "Tandem-x86_64.AppImage"
const val APPIMAGE_SHA_ASSET = "$APPIMAGE_ASSET.sha256"
const val APPIMAGE_SIG_ASSET = "$APPIMAGE_ASSET.sig"

/** The largest AppImage the updater downloads. */
const val MAX_APPIMAGE_BYTES = 256L * 1024 * 1024

const val DEFAULT_UPDATE_REPO = "YoruDev-Ryland/Tandem"

private val REPO = Regex("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}")

/** The repository releases come from: `TANDEM_UPDATE_REPO` when it is a plain owner/name, as on Android. */
fun updateRepo(env: Map<String, String> = System.getenv()): String =
    env["TANDEM_UPDATE_REPO"]?.takeIf { REPO.matches(it) } ?: DEFAULT_UPDATE_REPO

/** GitHub's latest published release of [repo]; drafts and prereleases are never "latest". */
fun latestReleaseUrl(repo: String) = "https://api.github.com/repos/$repo/releases/latest"

/** Downloads (finished or cut short) live beside the installed copy under this prefix, so the final move is a rename. */
private const val PART_PREFIX = ".tandem-update-"

/** What a check came to, in the words Settings' version row shows ([text]). */
sealed interface CheckResult {
    val text: String

    data class UpToDate(val version: String) : CheckResult {
        override val text: String get() = "Up to date ($version)"
    }

    /** A newer release: it is being downloaded, or is downloaded and installs once sync is idle. */
    data class Updating(val version: String) : CheckResult {
        override val text: String get() = "Updating to $version…"
    }

    data class Failed(val reason: String) : CheckResult {
        override val text: String get() = "Couldn't check: $reason"
    }

    /** Not due, automatic updates are off, or another check is running. */
    data object Skipped : CheckResult {
        override val text: String get() = "Already checking for an update"
    }
}

private class Refused(val reason: String) : Exception(reason)

/**
 * Thrown by [DesktopUpdater]'s apply when the installed copy was replaced but the service can't restart onto it: it
 * keeps running from the old file and says so.
 */
class RestartFailed(val reason: String) : Exception(reason)

/**
 * The Linux client's self-update, run by the service. It checks GitHub ([CheckSchedule], as on Android) for a newer
 * release of [repo], downloads its AppImage into [dir] (the installed copy's folder) with its checksum and signature,
 * and keeps it only when the Ed25519 signature by [publicKey] holds; anything else is deleted and the reason shown
 * ([note]). Only a strictly newer release counts (never a downgrade); a development build never updates.
 *
 * [installIfIdle] then [apply]s it once sync is idle ([installBlocker]): [apply] replaces the installed copy and
 * restarts (see [installAndRestart]). While [autoUpdate] is off nothing is checked or installed on its own;
 * `check(userAsked = true)` (Settings' Check now) still checks and installs.
 */
class DesktopUpdater(
    repo: String = updateRepo(),
    private val publicKey: PublicKey,
    private val store: UpdateStore,
    private val dir: File,
    private val appVersion: String,
    private val autoUpdate: () -> Boolean,
    private val apply: suspend (File) -> Unit,
    private val latestUrl: String = latestReleaseUrl(repo),
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val maxBytes: Long = MAX_APPIMAGE_BYTES,
    private val httpsOnly: Boolean = true,
    /** What a downloaded AppImage says it is (`<file> --version`, bounded); null when it doesn't start. */
    private val versionOf: (File) -> String? = ::appImageVersion,
) {
    /** This build's versionCode; null for a development build ("0.1.0-dev", "dev"), which never updates. */
    private val installedCode: Int? = ReleaseTag.versionCode("v$appVersion")?.takeUnless { appVersion.endsWith("-dev") }
    private val off get() = installedCode == null

    private val checking = Mutex()
    private val installing = Mutex()
    /** "Downloading 0.2.1…" or "Installing 0.2.1…" while that runs. */
    @Volatile private var transient: String? = null
    /** Why the ready update is held back, from the last [installIfIdle]. */
    @Volatile private var waitingOn: String? = null
    /** The versionCode handed to [apply] this process: not tried again on its own. */
    @Volatile private var attempted: Int? = null

    private val noteFlow = MutableStateFlow<UpdateNote?>(null)
    /** What Settings' version row shows from here; null when there is nothing to say. */
    val note: StateFlow<UpdateNote?> get() = noteFlow

    private val nudges = MutableStateFlow(0L)
    /** Bumped when an update became ready to install: the service looks at once rather than on its next poll. */
    val installNudges: StateFlow<Long> get() = nudges

    init {
        val r = store.data.value.ready
        val code = installedCode
        if (r != null && code != null && r.versionCode <= code) {
            log("update ${r.versionName} is installed")
            store.update { it.copy(ready = null, installWanted = false, failedInstall = null, lastError = null) }
        } else if (r != null && (code == null || !File(r.path).isFile)) {
            store.update { it.copy(ready = null, installWanted = false, failedInstall = null) }
        }
        // Downloads cut short, or no longer wanted: only this updater's files, never the installed copy.
        val keep = store.data.value.ready?.path
        dir.listFiles()?.filter { it.name.startsWith(PART_PREFIX) && it.path != keep }?.forEach { it.delete() }
        refresh()
    }

    @Synchronized
    private fun refresh() {
        val d = store.data.value
        val ready = d.ready
        noteFlow.value = when {
            off -> null
            transient != null -> UpdateNote(transient!!)
            d.lastError != null -> UpdateNote(d.lastError!!, failed = true)
            ready == null -> null
            !wantsInstall() -> UpdateNote("${ready.versionName} is downloaded. Check now installs it.")
            waitingOn != null -> UpdateNote("${ready.versionName} installs once sync is idle ($waitingOn)")
            else -> UpdateNote("Updating to ${ready.versionName}…")
        }
    }

    private fun save(f: (UpdateData) -> UpdateData) { store.update(f); refresh() }

    private fun setTransient(text: String?) { transient = text; refresh() }

    /** Whether a downloaded, checked update should go in once sync is idle. */
    fun wantsInstall(): Boolean {
        if (off) return false
        val d = store.data.value
        val r = d.ready ?: return false
        return when {
            d.installWanted -> true
            !autoUpdate() -> false
            else -> r.versionCode != d.failedInstall && r.versionCode != attempted
        }
    }

    /**
     * Asks GitHub when a check is due and automatic updates are on, or always with [force]. [userAsked] (Check now)
     * also marks a newer release to be installed whatever the setting says. [found] hears the answer as soon as it is
     * known, before a download (the IPC reply goes out then), and only once; the return value is the final outcome.
     */
    suspend fun check(
        sessionStart: Boolean = false,
        force: Boolean = false,
        userAsked: Boolean = false,
        found: (CheckResult) -> Unit = {},
    ): CheckResult {
        val told = java.util.concurrent.atomic.AtomicBoolean(false)
        return checkOnce(sessionStart, force, userAsked) { if (told.compareAndSet(false, true)) found(it) }
    }

    /** [check], with [found] called at most once. */
    private suspend fun checkOnce(sessionStart: Boolean, force: Boolean, userAsked: Boolean, found: (CheckResult) -> Unit): CheckResult {
        if (off) return CheckResult.Failed("this is a development build, which doesn't update itself").also(found)
        if (!force && (!autoUpdate() || !CheckSchedule.due(clock(), store.data.value.lastCheckAt, sessionStart))) return CheckResult.Skipped
        if (!checking.tryLock()) return CheckResult.Skipped.also(found)
        try {
            return withContext(Dispatchers.IO) { runCheck(userAsked, found) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing in a check may stop the service: say what went wrong and leave it for the next one.
            log("update check failed: ${e.javaClass.simpleName}: ${e.message}")
            dir.listFiles()?.filter { it.name.startsWith(PART_PREFIX) && it.path != store.data.value.ready?.path }?.forEach { it.delete() }
            save { it.copy(lastError = "Couldn't check for updates: ${e.message ?: e.javaClass.simpleName}") }
            return CheckResult.Failed(e.message ?: e.javaClass.simpleName).also(found)
        } finally {
            checking.unlock()
            setTransient(null)
        }
    }

    private fun runCheck(userAsked: Boolean, found: (CheckResult) -> Unit): CheckResult {
        store.update { it.copy(lastCheckAt = clock()) }
        fun failed(reason: String): CheckResult {
            log("update check failed: $reason")
            if (store.data.value.ready == null) save { it.copy(lastError = "Couldn't check for updates: $reason") }
            return CheckResult.Failed(reason).also(found)
        }
        val body = try {
            get(latestUrl, json = true, limit = 1024 * 1024)
        } catch (e: Refused) {
            return failed(e.reason)
        }
        val release = when (val p = parseRelease(String(body), httpsOnly, APPIMAGE_ASSET, APPIMAGE_SHA_ASSET)) {
            is ReleaseParse.Invalid -> return failed(p.reason)
            is ReleaseParse.Ok -> p.release
        }
        when (val d = decide(release, installedCode!!, debug = false)) {
            Decision.Off -> return CheckResult.Skipped
            Decision.UpToDate -> {
                store.data.value.ready?.let { File(it.path).delete() }
                save { it.copy(lastError = null, ready = null, installWanted = false, failedInstall = null) }
                return CheckResult.UpToDate(appVersion).also(found)
            }
            is Decision.Newer -> {
                val name = release.versionName
                val have = store.data.value.ready
                if (have != null && have.versionCode == release.versionCode && File(have.path).isFile) {
                    // Downloaded and checked already. Asked for: install it, even after a failure.
                    if (userAsked) save { it.copy(installWanted = true, lastError = null, failedInstall = null) }
                    else save { if (it.failedInstall == have.versionCode) it else it.copy(lastError = null) }
                    if (wantsInstall()) nudges.value++
                    return CheckResult.Updating(name).also(found)
                }
                if (!userAsked && have == null && store.data.value.failedInstall == release.versionCode) {
                    // In place already but this service couldn't restart onto it (RestartFailed): downloading it again
                    // would only clear the note. A newer release, or Check now, tries again.
                    log("update $name couldn't restart before: not downloading it again until a newer release or Check now")
                    return CheckResult.Skipped
                }
                val sig = release.assets.firstOrNull { it.name == APPIMAGE_SIG_ASSET }
                if (sig == null) {
                    log("update $name refused: the release has no $APPIMAGE_SIG_ASSET")
                    have?.let { File(it.path).delete() }
                    save { it.copy(ready = null, installWanted = false, failedInstall = null, lastError = "$name wasn't installed: the release has no $APPIMAGE_SIG_ASSET") }
                    return CheckResult.Failed("the release has no $APPIMAGE_SIG_ASSET").also(found)
                }
                found(CheckResult.Updating(name))
                return download(release, sig, userAsked)
            }
        }
    }

    private fun download(r: Release, sigAsset: ReleaseAsset, userAsked: Boolean): CheckResult {
        val name = r.versionName
        setTransient("Downloading $name…")
        store.data.value.ready?.let { File(it.path).delete() }
        store.update { it.copy(ready = null, installWanted = false, failedInstall = null) }
        dir.mkdirs()
        dir.listFiles()?.filter { it.name.startsWith(PART_PREFIX) }?.forEach { it.delete() }
        val part = File(dir, "$PART_PREFIX${r.versionCode}.part")
        fun fail(message: String): CheckResult {
            part.delete()
            log("update: $message")
            save { it.copy(lastError = message) }
            return CheckResult.Failed(message)
        }
        if (r.apk.size > maxBytes) return fail("Couldn't download $name: it is larger than ${maxBytes / (1024 * 1024)} MB")
        try {
            val sha = parseSha256(String(get(r.sha256.url, json = false, limit = 4096)))
                ?: return fail("Couldn't download $name: its checksum file can't be read")
            val sig = get(sigAsset.url, json = false, limit = 1024)
            if (sig.size != ED25519_SIG_BYTES) return fail("$name wasn't installed: its signature can't be read")
            getTo(r.apk.url, part, r.apk.size)
            if (part.length() != r.apk.size) return fail("Couldn't download $name: the download was cut short")
            // The signature is the trust: a checksum from the same release only catches a damaged download.
            val got = try {
                verifyAndHash(part, sig, publicKey)
            } catch (e: OutOfMemoryError) {
                return fail("$name wasn't installed: there isn't enough memory to check its signature")
            } ?: return fail("$name wasn't installed: its signature doesn't match")
            if (got != sha) return fail("$name wasn't installed: its checksum doesn't match $APPIMAGE_SHA_ASSET")
            // Executable only once it is known to be ours; then it must say it is the release it came as.
            Files.setPosixFilePermissions(part.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
            val says = versionOf(part) ?: return fail("$name wasn't installed: it doesn't start")
            if (says != name) return fail("$name wasn't installed: it says it is $says")
            save { it.copy(ready = ReadyApk(part.path, name, r.versionCode, got), lastError = null, installWanted = userAsked, failedInstall = null) }
            log("update $name downloaded and its signature checked")
            if (wantsInstall()) nudges.value++
            return CheckResult.Updating(name)
        } catch (e: Refused) {
            return fail("Couldn't download $name: ${e.reason}")
        } catch (e: IOException) {
            return fail("Couldn't download $name: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * In the sync session's queue (nothing else runs then): installs the ready update unless sync has work in hand.
     * Returns what holds it back, or null (installed, or nothing to install).
     */
    suspend fun installIfIdle(activity: () -> SyncActivity): String? {
        if (!wantsInstall()) return null
        val blocker = installBlocker(activity())
        if (blocker != null) {
            if (blocker != waitingOn) log("the update waits: $blocker")
            waitingOn = blocker
            refresh()
            return blocker
        }
        waitingOn = null
        install()
        return null
    }

    /**
     * Installs the ready update through [apply]. The file is hashed again first: one that changed since its signature
     * was checked is deleted, never installed. Call only while sync is idle (or no session runs).
     */
    suspend fun install() {
        if (off) return
        val ready = store.data.value.ready ?: return
        if (!installing.tryLock()) return
        try {
            val file = File(ready.path)
            val sha = try {
                withContext(Dispatchers.IO) { if (file.isFile) sha256Hex(file) else null }
            } catch (e: IOException) {
                log("update ${ready.versionName}: can't read the download (${e.message})")
                null
            }
            if (sha == null) return save { it.copy(ready = null, installWanted = false) }
            if (sha != ready.sha256) {
                file.delete()
                log("update ${ready.versionName}: the file changed after its signature was checked")
                return save { it.copy(ready = null, installWanted = false, lastError = "${ready.versionName} wasn't installed: it changed after its signature was checked") }
            }
            attempted = ready.versionCode
            store.update { it.copy(installWanted = false, lastError = null, failedInstall = null) }
            setTransient("Installing ${ready.versionName}…")
            log("installing update ${ready.versionName}")
            try {
                withContext(Dispatchers.IO) { apply(file) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RestartFailed) {
                // The installed copy is the new one; this process keeps syncing from the old file until it restarts.
                log("update ${ready.versionName} is in place but the service couldn't restart onto it: ${e.reason}")
                transient = null
                return save { it.copy(ready = null, installWanted = false, failedInstall = ready.versionCode, lastError = "Couldn't restart onto ${ready.versionName}: ${e.reason}") }
            } catch (e: Exception) {
                log("update ${ready.versionName} not installed: ${e.message}")
                transient = null
                return save { it.copy(lastError = "Couldn't install ${ready.versionName}: ${e.message ?: e.javaClass.simpleName}", failedInstall = ready.versionCode, installWanted = false) }
            }
            // [apply] normally ends this process; if it returns, the installed copy is the new one.
            transient = null
            save { it.copy(ready = null, installWanted = false, failedInstall = null, lastError = null) }
        } finally {
            installing.unlock()
        }
    }

    // ---- http ----

    private fun request(url: String, json: Boolean): Request = Request.Builder().url(url)
        .header("Accept", if (json) "application/vnd.github+json" else "application/octet-stream")
        .header("User-Agent", "Tandem-Linux-Updater")
        .build()

    private fun get(url: String, json: Boolean, limit: Int): ByteArray = try {
        http.newCall(request(url, json)).execute().use { resp ->
            if (!resp.isSuccessful) throw Refused(
                if (json && resp.code == 404) "no release is published yet" else "GitHub answered ${resp.code}",
            )
            val out = java.io.ByteArrayOutputStream()
            copyCapped(resp.body.byteStream(), out, limit.toLong()) { throw Refused("GitHub's answer is too large") }
            out.toByteArray()
        }
    } catch (e: IOException) {
        throw Refused("GitHub can't be reached")
    } catch (e: IllegalArgumentException) {
        throw Refused("the release has a link that can't be used")
    }

    private fun getTo(url: String, to: File, size: Long) {
        val resp = try {
            http.newCall(request(url, json = false)).execute()
        } catch (e: IOException) {
            throw Refused("GitHub can't be reached")
        } catch (e: IllegalArgumentException) {
            throw Refused("the release has a link that can't be used")
        }
        resp.use {
            if (!it.isSuccessful) throw Refused("GitHub answered ${it.code}")
            to.outputStream().use { out ->
                copyCapped(it.body.byteStream(), out, minOf(size, maxBytes)) { throw Refused("it is larger than GitHub said") }
                out.fd.sync()
            }
        }
    }

    private inline fun copyCapped(src: java.io.InputStream, out: java.io.OutputStream, limit: Long, over: () -> Nothing) {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = src.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) over()
            out.write(buf, 0, n)
        }
    }
}

private fun sha256Hex(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/**
 * The service's [DesktopUpdater.apply]: moves the checked download over the installed copy (one rename, in the same
 * folder), then restarts onto it as [Installer.restartSelf] says: under the unit by exiting non-zero (the unit's
 * Restart=on-failure brings up the new copy after RestartSec), otherwise by exiting 0 once a starter waits. A running
 * UI is told to relaunch only then. When no restart can work it throws [RestartFailed] and this process keeps
 * syncing. [exit] ends the process with a code.
 */
suspend fun installAndRestart(installer: Installer, runtime: File, file: File, log: (String) -> Unit, exit: (Int) -> Unit) {
    if (!installer.isInstalled()) throw IOException("Tandem isn't installed")
    installer.upgradeFrom(file, move = true)
    val code = when (val plan = installer.restartSelf()) {
        is SelfRestart.Stay -> throw RestartFailed(plan.reason)
        is SelfRestart.ExitForSystemd -> plan.code
        SelfRestart.ExitNow -> 0
    }
    log("the installed copy is updated; restarting (exit $code)")
    UiInstance.tell(runtime, UiInstance.RELAUNCH)
    delay(1_000)
    exit(code)
}

/**
 * Settings' Check now: checks at once and installs a newer verified release once sync is idle, whatever the
 * automatic-updates setting says. The answer goes out as soon as the check knows it, before any download.
 */
fun registerUpdateHandler(server: IpcServer, updater: DesktopUpdater, scope: CoroutineScope) {
    server.on(IpcRequest.CheckUpdate::class) {
        val first = CompletableDeferred<CheckResult>()
        scope.launch {
            try {
                first.complete(updater.check(force = true, userAsked = true) { first.complete(it) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Never let a check take the service's scope (and with it sync and this socket) down.
                first.complete(CheckResult.Failed(e.message ?: e.javaClass.simpleName))
            } finally {
                first.complete(CheckResult.Failed("the check stopped"))
            }
        }
        val r = first.await()
        IpcMessage.UpdateCheck(r.text, failed = r is CheckResult.Failed)
    }
}
