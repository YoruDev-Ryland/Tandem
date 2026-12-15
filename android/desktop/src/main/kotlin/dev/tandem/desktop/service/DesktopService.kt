package dev.tandem.desktop.service

import dev.tandem.app.api.Api
import dev.tandem.app.api.ApiException
import dev.tandem.app.api.encodeKey
import dev.tandem.app.api.encodeSegment
import dev.tandem.app.api.isRevoked
import dev.tandem.app.fs.Fs
import dev.tandem.app.fs.FsUnavailableException
import dev.tandem.app.model.ConflictReason
import dev.tandem.app.model.ConflictRow
import dev.tandem.app.model.DeviceStatusRequest
import dev.tandem.app.modules.ModuleRegistry
import dev.tandem.app.modules.eden.EdenLayout
import dev.tandem.app.modules.eden.EdenModule
import dev.tandem.app.service.RescanSlot
import dev.tandem.app.service.SessionFlows
import dev.tandem.app.service.SessionHost
import dev.tandem.app.service.SyncActivity
import dev.tandem.app.service.SyncSession
import dev.tandem.app.service.SyncWork
import dev.tandem.app.update.CheckSchedule
import dev.tandem.app.sync.DeliveryApplierOptions
import dev.tandem.app.sync.ReceivedDelivery
import dev.tandem.app.sync.UploadedItem
import dev.tandem.app.sync.StateStore
import dev.tandem.app.sync.WaitingDelivery
import dev.tandem.desktop.fs.RecursiveWatcher
import dev.tandem.desktop.tandemVersion
import dev.tandem.desktop.update.DesktopUpdater
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable

/**
 * The Linux background service (`tandem service`): runs the shared [SyncSession] while this PC is signed in, not
 * revoked and not paused, and is the session's [SessionHost] (plain files through [fs], recursive inotify watching, no
 * screen, no Shizuku). It publishes [state] for the tray and window and tells the user what needs them through
 * [NotificationPolicy].
 *
 * Files under [DesktopPaths.state]: state.json (the shared StateStore, holding only a fingerprint of the key),
 * device.key (mode 0600), pause.json, settings.json, account.json. Backups go under `data/backups`.
 *
 * Structure like Android's SyncService: [run] supervises; every change of sign-in, pause or the settings a session
 * is built from restarts the supervisor, which then starts a fresh session (whose first work is a full scan). A
 * session that fails restarts after [restartDelayMillis]. Errors never end [run].
 */
class DesktopService(
    private val paths: DesktopPaths,
    private val api: (url: String, key: String) -> Api,
    private val fs: Fs,
    notifier: Notifications,
    /** Wall-clock ms: the pause expiry, "since" and "recent" times, the unreachable rule. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Monotonic ms, for the delivery poll. */
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit = { println(it) },
    private val appVersion: String = tandemVersion(),
    private val restartDelayMillis: Long = 5_000L,
    /** The self-update (null in a dev run or before Tandem is installed): checked and installed from here. */
    private val updater: DesktopUpdater? = null,
    private val installPollMillis: Long = 30_000L,
) {
    @Serializable private data class Account(val deviceName: String? = null)

    init { ensureDir(paths.state) }

    private val store = StateStore(File(paths.state, "state.json"))
    private val keyFile = KeyFile(File(paths.state, "device.key"))
    private val pauseState = PauseState(File(paths.state, "pause.json"), clock)
    private val settingsFile = File(paths.state, "settings.json")
    private val accountFile = File(paths.state, "account.json")
    /**
     * Present while this PC has a sign-in it could lose: written at sign-in, removed by a sign-out the user made.
     * The "isn't signed in" notice is about losing a sign-in, so a PC that never had one (first run, setup) and one
     * the user signed out of never get it, across restarts too.
     */
    private val signedInMark = File(paths.state, "signed-in")
    /** The Eden data folder the sync state was learnt from (eden-root): a switch forgets it first. */
    private val edenPin = DataRootPin(File(paths.state, "eden-root"), forget = { store.queueForget(listOf(EDEN)) },
        restart = ::reload, pending = { EDEN in store.pendingForget }, log = { log(it) })

    /** autoApply lives in state.json (the session reads it there); the rest in settings.json. */
    @Volatile private var settings: DesktopSettings =
        (readJson(settingsFile, DesktopSettings.serializer()) ?: DesktopSettings()).copy(autoApply = store.settings.autoApply)
    @Volatile private var deviceName: String? = readJson(accountFile, Account.serializer())?.deviceName

    /** Notices leave on their own thread: publish() runs on sync threads and must never wait on D-Bus. */
    private val notices = AsyncNotifications(notifier, log)
    private val policy = NotificationPolicy(notices).also { it.enabled = settings.notifications }
    private val flows = SessionFlows()
    private val reloads = MutableStateFlow(0)
    private val needsYouAsks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Volatile private var session: SyncSession? = null
    @Volatile private var registry: ModuleRegistry = registryFor(settings)
    @Volatile private var lastContact: Long? = null
    @Volatile private var needsYou: List<NeedsYou> = emptyList()
    /** The user signed out here: no "isn't signed in" notice for that. */
    @Volatile private var userSignedOut = false
    private lateinit var rescans: RescanSlot
    private lateinit var scope: CoroutineScope
    /** Held while a session runs: an update installs outside a session only when it can take this. */
    private val syncLock = Mutex()

    /** Delivery id -> when it was first seen waiting. */
    private val waitingSince = ConcurrentHashMap<String, Long>()
    private val recent = ArrayDeque<RecentEvent>()

    private val stateFlow = MutableStateFlow(snapshot())
    val state: StateFlow<ServiceState> get() = stateFlow

    /** Runs the service until cancelled. Never returns normally. */
    suspend fun run(): Nothing = coroutineScope {
        rescans = RescanSlot(this)
        scope = this
        log("service started (Tandem $appVersion)")
        updater?.let { u -> launch { updates(u) } }
        launch { flows.waiting.collect(::onWaiting) }
        launch { flows.running.collect { publish() } }
        launch { flows.deliveryNudges.collect { askNeedsYou() } }
        launch { needsYouAsks.collect { refreshNeedsYou() } }
        // Also feeds the unreachable rule while nothing else happens, and resends notices the daemon didn't take.
        launch { every(TICK_MS) { publish(); policy.retryFailed() } }
        launch { every(NEEDS_YOU_MS) { askNeedsYou() } }
        reloads.collectLatest { supervise() }
        awaitCancellation()
    }

    /** "Sync now": a full scan in the running session. */
    fun syncNow() {
        if (session?.requestScan() != true) log("sync now: no sync session is running")
    }

    /** Pauses syncing for [millis]: the session ends now and a new one starts (with a full scan) when it expires. */
    fun pause(millis: Long) {
        pauseState.pause(millis)
        log("paused for ${millis / 60_000} min")
        reload()
    }

    fun resume() {
        pauseState.resume()
        log("resumed")
        reload()
    }

    /**
     * Signs this PC in with device [key] on [url] (from a login or a pairing; [deviceId] when the answer had it, else
     * it is asked of the server later). The key goes to device.key (0600); what this PC knew of another sign-in is
     * forgotten at the next session start.
     */
    @Synchronized
    fun setCredentials(url: String, key: String, deviceName: String, deviceId: String? = null) {
        keyFile.write(key)
        store.signIn(url.trimEnd('/'), keyId(key), deviceId.orEmpty(), registry.all().map { it.emulatorId })
        this.deviceName = deviceName
        writeJsonAtomic(accountFile, Account.serializer(), Account(deviceName))
        userSignedOut = false
        markSignedIn()
        needsYou = emptyList()
        policy.signedIn()
        log("signed in to ${url.trimEnd('/')} as $deviceName")
        reload()
    }

    @Synchronized
    fun signOut() {
        store.signOut(registry.all().map { it.emulatorId })
        keyFile.delete()
        deviceName = null
        accountFile.delete()
        signedInMark.delete()
        userSignedOut = true
        needsYou = emptyList()
        log("signed out")
        reload()
    }

    @Synchronized
    fun updateSettings(s: DesktopSettings) {
        val old = settings
        writeJsonAtomic(settingsFile, DesktopSettings.serializer(), s)
        if (store.settings.autoApply != s.autoApply) store.updateSettings { it.copy(autoApply = s.autoApply) }
        settings = s
        policy.enabled = s.notifications
        if (old.edenFolder != s.edenFolder) {
            // What this PC knew describes the old folder: the next session first-syncs the new one under server review.
            store.queueForget(listOf(EDEN))
            edenPin.reset()
            registry = registryFor(s)
        }
        // The session is built from both: a new one picks them up.
        if (old.autoApply != s.autoApply || old.edenFolder != s.edenFolder) reload()
        publish()
    }

    // ---- supervision ----

    private fun reload() {
        reloads.update { it + 1 }
        publish()
    }

    private fun markSignedIn() {
        if (!signedInMark.exists()) runCatching { writeAtomic(signedInMark, "1\n".toByteArray(), private = false) }
    }

    /** One supervisor pass: waits while signed out, revoked or paused; otherwise runs sessions, restarting failed ones. */
    private suspend fun supervise(): Nothing {
        while (true) {
            // The previous session has ended (collectLatest joins it): forgets recorded since can no longer be undone.
            store.applyPendingForget().takeIf { it.isNotEmpty() }?.let { log("forgot what this PC knew of ${it.sorted()}") }
            val creds = credentials()
            if (creds == null) {
                policy.forgetOutage()
                log("not signed in: open Tandem to sign in")
                if (!userSignedOut && signedInMark.exists()) policy.signedOut()
                publish()
                awaitCancellation()
            }
            markSignedIn()
            if (store.revoked) {
                policy.forgetOutage()
                log("this PC was removed from the server: not syncing")
                publish()
                awaitCancellation()
            }
            if (pauseState.isPaused()) {
                policy.forgetOutage()
                log("paused until ${pauseState.untilMillis}")
                publish()
                // In steps, so a wall-clock jump (suspend, resume) is noticed within a minute.
                while (true) {
                    val left = (pauseState.untilMillis ?: break) - clock()
                    delay(left.coerceIn(1, PAUSE_STEP_MS))
                }
                pauseState.resume()
                log("pause ended")
                continue
            }
            try {
                runSession(creds.first, creds.second)
            } catch (e: CancellationException) {
                throw e
            } catch (e: FsUnavailableException) {
                log("file access failed (${e.message}); restarting in ${restartDelayMillis / 1000} s")
            } catch (e: Throwable) {
                log("session failed: ${e.javaClass.simpleName}: ${e.message}; restarting in ${restartDelayMillis / 1000} s")
            }
            publish()
            delay(restartDelayMillis)
        }
    }

    private suspend fun runSession(url: String, key: String): Nothing {
        syncLock.lock()
        try {
            runLockedSession(url, key)
        } finally {
            syncLock.unlock()
        }
    }

    private suspend fun runLockedSession(url: String, key: String): Nothing {
        val host = Host(key)
        val sess = SyncSession(
            host, store, registry, url, key,
            appVersion = appVersion,
            shizukuOk = { true },   // there is no Shizuku on Linux
            onConflict = { askNeedsYou() },
            alert = log,            // the policy tells the user about waiting saves
            cacheDir = File(paths.data, "cache"),
            platform = "linux",
            sessionFlows = flows,
            applier = DeliveryApplierOptions(
                configAndVault = false,
                vaultRoot = File(paths.data, "vault").path,   // never written on Linux
                backupsRoot = File(paths.data, "backups").path,
            ),
        )
        session = sess
        try {
            sess.run()
        } finally {
            host.close()
            if (session === sess) session = null
        }
    }

    /** The server and key to sync with, or null when not signed in (or device.key isn't the key state.json signed in with). */
    private fun credentials(): Pair<String, String>? {
        val url = store.serverUrl?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
        val key = keyFile.read() ?: return null
        if (store.deviceKey != keyId(key)) {
            log("device.key isn't the key this PC signed in with: not syncing")
            return null
        }
        return url to key
    }

    private fun registryFor(s: DesktopSettings) = ModuleRegistry(listOf(edenPin.guard(EdenModule(EdenLayout.Linux(
        paths.home.path, paths.dataHome.path, paths.configHome.path, s.edenFolder?.takeIf { it.isNotBlank() })))))

    /** 401 device_revoked for [key]: remember it, say so once, and stop syncing until a new sign-in. */
    private fun onRevoked(key: String) {
        if (keyFile.read() != key) return   // a late answer for a key a new sign-in replaced
        if (store.markRevoked(keyId(key))) {
            log("the server says this PC was removed: sync stopped")
            policy.revoked()
        }
        reload()
    }

    // ---- updates ----

    /**
     * Checks for an update when one is due (every [CheckSchedule.POLL_MS]; a session start checks too), and installs
     * a ready one once sync is idle: through the live session's queue (its [Host.installUpdateIfIdle]), or at once
     * while no session runs (paused, signed out: nothing syncs). A newly ready update is looked at at once.
     */
    private suspend fun updates(u: DesktopUpdater): Unit = coroutineScope {
        launch { u.note.collect { publish() } }
        launch {
            while (true) {
                guarded("update check") { u.check() }
                delay(CheckSchedule.POLL_MS)
            }
        }
        val ticks = flow { while (true) { emit(Unit); delay(installPollMillis) } }
        merge(ticks, u.installNudges.map { }).collect {
            guarded("update install") {
                if (!u.wantsInstall()) return@guarded
                val s = session
                when {
                    s?.isLive == true -> s.offer(SyncWork.InstallUpdate)
                    s == null && syncLock.tryLock() -> try {
                        log("installing the update: no sync session is running")
                        u.install()
                    } finally {
                        syncLock.unlock()
                    }
                    else -> {}   // a session is starting: its queue takes it once it runs
                }
            }
        }
    }

    /**
     * Runs one step of the updater so that nothing it throws reaches [run]'s scope: an update problem is logged and
     * waits for the next try, and sync and the socket go on.
     */
    private suspend fun guarded(what: String, step: suspend () -> Unit) {
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("$what failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ---- what the session publishes ----

    private fun onWaiting(list: List<WaitingDelivery>) {
        val now = clock()
        for (w in list) waitingSince.putIfAbsent(w.deliveryId, now)
        if (waitingSince.size > 200 && list.isNotEmpty()) waitingSince.keys.retainAll(list.map { it.deliveryId }.toSet())
        policy.waiting(list)
        publish()
    }

    /** A local event for "Recent": newest first, the last [MAX_RECENT]. */
    private fun addRecent(text: String) {
        synchronized(recent) {
            recent.addFirst(RecentEvent(text, clock()))
            while (recent.size > MAX_RECENT) recent.removeLast()
        }
        publish()
    }

    private fun onUploaded(u: UploadedItem) = addRecent("${u.displayName?.takeIf { it.isNotBlank() } ?: u.gameKey} sent to the server")

    private fun onApplied(d: ReceivedDelivery) {
        val game = d.displayName?.takeIf { it.isNotBlank() } ?: d.gameKey ?: "A save"
        addRecent(if (d.fromDeviceName != null) "$game arrived from ${d.fromDeviceName}" else "$game arrived")
    }

    /** Waits until the notices handed over so far reached the notifier (tests). */
    internal fun awaitNotices(timeoutMillis: Long = 5_000) = notices.awaitIdle(timeoutMillis)

    private fun askNeedsYou() {
        needsYouAsks.tryEmit(Unit)
    }

    /** The open conflicts this PC has a side in, from the server's conflicts list (the Android Conflicts screen's). */
    private suspend fun refreshNeedsYou() {
        if (session?.isLive != true) return
        val (url, key) = credentials() ?: return
        try {
            val a = api(url, key)
            val me = store.deviceId?.takeIf { it.isNotBlank() } ?: a.me().id.also { store.deviceId = it }
            val mine = a.conflicts().filter { r -> r.sides.size >= 2 && r.sides.any { it.deviceId == me } }
            val list = mine.map { it.itemId to needsYouOf(it) }
            needsYou = list.map { it.second }
            policy.needsYou(list)
            publish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.isRevoked) onRevoked(key) else log("conflicts check failed: ${e.status} ${e.code}")
        } catch (e: Exception) {
            log("conflicts check failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun needsYouOf(r: ConflictRow) = NeedsYou(
        kind = if (r.reason == ConflictReason.FirstSync) "firstSync" else "conflict",
        title = r.displayName ?: r.gameKey,
        webPath = "/games/${encodeSegment(r.emulatorId)}/${encodeKey(r.gameKey)}/conflict",
    )

    // ---- state ----

    @Synchronized
    private fun publish() {
        policy.reachability(session?.online, clock())
        stateFlow.value = snapshot()
    }

    private fun snapshot(): ServiceState {
        val sess = session
        val engine = sess?.engine
        val counts = engine?.itemCounts().orEmpty()
        val running = flows.running.value
        val now = clock()
        return ServiceState(
            signedIn = !store.serverUrl.isNullOrBlank() && store.deviceKey != null && keyFile.read() != null,
            serverUrl = store.serverUrl,
            deviceName = deviceName,
            online = sess?.online,
            lastCheckMillis = lastContact ?: store.lastSyncedAt,
            pausedUntilMillis = pauseState.untilMillis,
            revoked = store.revoked,
            needsYou = needsYou,
            waiting = flows.waiting.value.map {
                Waiting(it.displayName ?: it.gameKey ?: "A save", it.fromDeviceName, waitingSince[it.deliveryId] ?: now)
            },
            recent = synchronized(recent) { recent.toList() },
            emulators = engine?.detectedEmulators().orEmpty().map { d ->
                EmulatorRow(d.emulatorId, registry.byId(d.emulatorId)?.displayName ?: d.emulatorId, d.dataRoot,
                    counts[d.emulatorId] ?: 0, d.emulatorId in running)
            },
            settings = settings,
            appVersion = appVersion,
            update = updater?.note?.value,
        )
    }

    /** One session's host: its watcher and its key; the rest is the service's. */
    private inner class Host(private val key: String) : SessionHost {
        override val fs: Fs get() = this@DesktopService.fs
        private val lock = Any()
        private var watcher: RecursiveWatcher? = null
        @Volatile private var onChanged: ((String) -> Unit)? = null

        /** Replaces the previous watch: [RecursiveWatcher.watch] adds, so everything is unwatched first. */
        override fun watch(dirs: List<String>, onChanged: (dir: String) -> Unit) = synchronized(lock) {
            val w = watcher ?: RecursiveWatcher { dir -> this.onChanged?.invoke(dir) }.also { watcher = it }
            w.unwatchAll()
            this.onChanged = onChanged
            w.watch(dirs)
        }

        override fun unwatchAll() = synchronized(lock) { watcher?.unwatchAll() ?: Unit }

        fun close() = synchronized(lock) {
            watcher?.close()
            watcher = null
            onChanged = null
        }

        override fun screenOn() = true   // nothing tells a desktop's idle apart from play: monitor at the normal pace
        override fun elapsedRealtime() = elapsed()
        override fun log(msg: String) = this@DesktopService.log(msg)
        override fun publish() = this@DesktopService.publish()
        override fun synced() {
            val now = clock()
            lastContact = now
            runCatching { store.markSynced(now) }
        }
        override fun scanFinished(succeeded: Boolean) {
            if (!succeeded) log("full scan left work for later")
        }
        override fun statusAccepted(req: DeviceStatusRequest) {
            lastContact = clock()
        }
        override fun onRevoked(key: String) = this@DesktopService.onRevoked(key)
        override fun sessionStarted() {
            askNeedsYou()
            updater?.let { u -> scope.launch { guarded("update check") { u.check(sessionStart = true) } } }
        }
        override suspend fun installUpdateIfIdle(activity: () -> SyncActivity) {
            updater?.let { u -> guarded("update install") { u.installIfIdle(activity) } }
        }
        override fun versionOf(pkg: String): String? = null   // Eden's version isn't known from its files
        override val rescans: RescanSlot get() = this@DesktopService.rescans
        override fun uploaded(item: UploadedItem) = onUploaded(item)
        override fun applied(delivery: ReceivedDelivery) = onApplied(delivery)
    }

    private suspend fun every(ms: Long, f: () -> Unit) {
        while (true) {
            delay(ms)
            f()
        }
    }

    private companion object {
        const val TICK_MS = 60_000L
        const val NEEDS_YOU_MS = 5 * 60_000L
        const val PAUSE_STEP_MS = 60_000L
        const val MAX_RECENT = 10
        const val EDEN = "eden"
    }
}
