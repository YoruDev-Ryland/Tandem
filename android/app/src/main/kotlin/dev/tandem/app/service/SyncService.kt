package dev.tandem.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import dev.tandem.app.BuildConfig
import dev.tandem.app.api.ApiClient
import dev.tandem.app.fs.FsUnavailableException
import dev.tandem.app.fs.RemoteFs
import dev.tandem.app.fs.ShizukuState
import dev.tandem.app.model.DeviceStatusRequest
import dev.tandem.app.modules.ModuleRegistry
import dev.tandem.app.sync.StateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import dev.tandem.app.update.AppUpdates
import dev.tandem.app.update.CheckSchedule

/**
 * The specialUse foreground service that runs the sync while Shizuku is ready.
 *
 * Structure: one [CoroutineScope] on [Dispatchers.IO]. A supervisor coroutine follows the Shizuku state and a
 * reload counter; each `Ready` (or reload) starts a fresh *session* and cancels the previous one. A session binds the
 * shell, builds [RemoteFs] and runs a [SyncSession] over it (the loop shared with the desktop: full scan, watching, and
 * one [WorkQueue] fed by the ticker, process monitor, server event stream, delivery poll and periodic full scan). This
 * service is the session's [SessionHost]: watching through the shell, screen state, notifications, the app updater.
 *
 * Errors never crash the service: each work item is caught and logged. [FsUnavailableException] (the shell died or
 * Shizuku went away) ends the session; it restarts after a short delay while Shizuku stays ready.
 */
class SyncService : Service() {
    companion object {
        const val ACTION_SCAN = "dev.tandem.app.action.SCAN"
        const val ACTION_APPLY = "dev.tandem.app.action.APPLY"
        /** Settings, server URL or device key changed: rebuild the engine and applier. */
        const val ACTION_RELOAD = "dev.tandem.app.action.RELOAD"

        private const val RESTART_DELAY_MS = 5_000L
        private const val BIND_TIMEOUT_MS = 30_000L
        /** How often a ready app update looks for idle sync. */
        private const val UPDATE_INSTALL_POLL_MS = 30_000L

        /**
         * Runs [start], logging instead of throwing when Android refuses it: from Android 12 a foreground-service start
         * while the app is in the background throws ForegroundServiceStartNotAllowedException (an
         * IllegalStateException). Returns whether it started.
         */
        fun guardedStart(start: () -> Unit): Boolean = try {
            start()
            true
        } catch (e: IllegalStateException) {
            LogBuffer.add("sync service start refused: ${e.message}")
            false
        }

        /** [start] for callers that may run in the background (a request finishing after the app left the screen). */
        fun tryStart(context: Context, action: String? = null): Boolean = guardedStart { start(context, action) }

        /** Stops sync (sign-out). Nothing restarts it until a sign-in: the launcher and boot start it only with a key. */
        fun stop(context: Context) {
            context.stopService(Intent(context, SyncService::class.java))
        }

        fun start(context: Context, action: String? = null) {
            context.startForegroundService(Intent(context, SyncService::class.java).setAction(action))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reloads = MutableStateFlow(0)
    /** The current Shizuku-ready session; it is live (offers work, has an engine) only from its first scan to its end. */
    @Volatile private var session: SyncSession? = null
    /** One pending rescan for the whole service, across sessions. */
    private val rescans = RescanSlot(scope)
    /** The last status the server accepted, with the server and key it was sent with. */
    private class SentStatus(val url: String, val key: String, val req: DeviceStatusRequest)
    @Volatile private var lastStatus: SentStatus? = null
    @Volatile private var destroyed = false
    /** Held by a sync session from its bind to its end: an app update outside a session installs only without it. */
    private val syncLock = Mutex()
    /** The last reason an app update waited, so the log says it once. */
    @Volatile private var updateWait: String? = null

    private lateinit var notifier: Notifier
    private lateinit var store: StateStore
    private val gate by lazy { AppGraph.gate(this) }
    private val registry = ModuleRegistry.default()
    private val log: (String) -> Unit = LogBuffer::add

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = AppGraph.store(this)
        notifier = Notifier(this) { store.serverUrl }.also { it.ensureChannels() }
        gate   // starts the Shizuku listeners on the main thread
        goForeground()
        log("service started (app ${BuildConfig.VERSION_NAME})")
        AppGraph.sessions.start(scope) { supervise() }   // joins a previous instance's supervisor first
        scope.launch { updates() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()   // required after every startForegroundService
        if (store.revoked) {
            log("this device was removed from the server: sync stays off")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_SCAN -> if (session?.requestScan() != true) log("scan requested, but sync isn't running")
            ACTION_APPLY -> if (session?.requestApply() != true) log("apply requested, but sync isn't running")
            ACTION_RELOAD -> { log("settings changed, restarting sync"); reloads.value++ }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        log("service stopped")
        destroyed = true
        scope.cancel()
        AppGraph.snapshot.value = ServiceSnapshot(running = false, status = "Not running", scans = AppGraph.fullScans.get(), failedScans = AppGraph.failedScans.get())
        AppGraph.sessionFlows.end(null)   // drops the live session's late writes too
        super.onDestroy()
    }

    private fun goForeground() {
        val n = notifier.status(currentText())
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(Notifier.ID_STATUS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(Notifier.ID_STATUS, n)
            }
        } catch (e: Exception) {
            log("startForeground failed, stopping: ${e.message}")
            stopSelf()
        }
    }

    // ---- lifecycle ----

    private suspend fun supervise() {
        combine(gate.state, reloads) { st, _ -> st }.collectLatest { st ->
            publish()
            if (st != ShizukuState.Ready) {
                log("Shizuku $st: waiting")
                reportShizukuOff()
                return@collectLatest
            }
            while (true) {
                try {
                    runSession()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FsUnavailableException) {
                    log("shell unavailable (${e.message}); restarting in ${RESTART_DELAY_MS / 1000} s")
                } catch (e: Throwable) {
                    log("session failed: ${e.javaClass.simpleName}: ${e.message}; restarting in ${RESTART_DELAY_MS / 1000} s")
                }
                session = null
                publish()
                delay(RESTART_DELAY_MS)
                gate.refresh()
            }
        }
    }

    /** One Shizuku-ready session. Returns only by throwing (or never, when not signed in). */
    private suspend fun runSession(): Unit = coroutineScope {
        // The previous session has ended (collectLatest joins it): forgets recorded since can no longer be undone.
        prepareSession(store).takeIf { it.isNotEmpty() }?.let { log("forgot what this device knew of ${it.sorted()}; their next uploads are fresh") }
        val url = store.serverUrl?.trimEnd('/')
        val key = store.deviceKey
        if (url.isNullOrBlank() || key.isNullOrBlank()) {
            log("not signed in: set the server and sign in on the Tandem screen")
            publish()
            awaitCancellation()
        }
        if (store.revoked) {
            log("this device was removed from the server: not syncing")
            publish()
            awaitCancellation()
        }
        syncLock.lock()   // released when this session ends, however it ends
        coroutineContext.job.invokeOnCompletion { syncLock.unlock() }
        val shell = try {
            withContext(Dispatchers.Main) { withTimeout(BIND_TIMEOUT_MS) { gate.bind() } }
        } catch (e: TimeoutCancellationException) {
            log("shell bind timed out after ${BIND_TIMEOUT_MS / 1000} s")
            throw FsUnavailableException("shell bind timed out")
        }
        val fs = RemoteFs(shell)
        val sess = SyncSession(
            Host(fs, url, key), store, registry, url, key,
            appVersion = BuildConfig.VERSION_NAME,
            shizukuOk = { gate.state.value == ShizukuState.Ready },
            onConflict = notifier::conflict,
            alert = notifier::alert,
            cacheDir = cacheDir,
            platform = "android",
            sessionFlows = AppGraph.sessionFlows,
        )
        session = sess
        try {
            sess.run()
        } finally {
            if (session === sess) session = null
        }
    }

    /** One session's host: its shell-backed [fs], and the server and key it signed in with; the rest is this service's. */
    private inner class Host(override val fs: RemoteFs, private val url: String, private val key: String) : SessionHost {
        override fun watch(dirs: List<String>, onChanged: (dir: String) -> Unit) =
            fs.watch(dirs) { dir, _ -> onChanged(dir) }   // oneway binder thread: only bookkeeping
        override fun unwatchAll() = fs.unwatchAll()
        override fun screenOn(): Boolean = this@SyncService.screenOn()
        override fun elapsedRealtime(): Long = android.os.SystemClock.elapsedRealtime()
        override fun log(msg: String) = this@SyncService.log(msg)
        override fun publish() = this@SyncService.publish()
        override fun synced() = AppGraph.synced(this@SyncService)
        override fun scanFinished(succeeded: Boolean) = countScan(succeeded)
        override fun statusAccepted(req: DeviceStatusRequest) {
            lastStatus = SentStatus(url, key, req)
        }
        override fun onRevoked(key: String) = this@SyncService.onRevoked(key)
        override fun sessionStarted() = AppUpdates.checkSoon(this@SyncService, sessionStart = true)
        override suspend fun installUpdateIfIdle(activity: () -> SyncActivity) = installUpdate(activity)
        override fun versionOf(pkg: String): String? = this@SyncService.versionOf(pkg)
        override val rescans: RescanSlot get() = this@SyncService.rescans
    }

    // ---- app updates ----

    /**
     * Checks for an app update when one is due (every [CheckSchedule.POLL_MS]; a session start checks too), and
     * installs a ready one once sync is idle: through the live session's queue ([installUpdate]), or at once while no
     * session runs (nothing syncs then). Install now nudges it at once.
     */
    private suspend fun updates(): Unit = coroutineScope {
        val u = AppUpdates.updater(this@SyncService)
        launch {
            while (true) {
                u.check()
                delay(CheckSchedule.POLL_MS)
            }
        }
        val ticks = flow { while (true) { emit(Unit); delay(UPDATE_INSTALL_POLL_MS) } }
        merge(ticks, AppUpdates.installNudges.map { }).collect {
            if (!u.wantsInstall()) return@collect
            val s = session?.takeIf { it.isLive }
            when {
                s != null -> s.offer(SyncWork.InstallUpdate)
                syncLock.tryLock() -> try {
                    log("installing the app update: no sync session is running")
                    u.install(AppUpdates.installer(this@SyncService))
                } finally {
                    syncLock.unlock()
                }
                else -> {}   // a session is starting: its queue takes it once it runs
            }
        }
    }

    /** In the queue's consumer, so nothing else runs: installs the ready update unless sync has work in hand. */
    private suspend fun installUpdate(activity: () -> SyncActivity) {
        val u = AppUpdates.updater(this)
        if (!u.wantsInstall()) return
        val blocker = installBlocker(activity())
        if (blocker != null) {
            if (blocker != updateWait) log("the app update waits: $blocker")
            updateWait = blocker
            return
        }
        updateWait = null
        u.install(AppUpdates.installer(this))
    }

    /** Best effort: tells the server Shizuku is off, resending the last emulator list so it isn't wiped. */
    private suspend fun reportShizukuOff() {
        val sent = lastStatus ?: return
        val url = store.serverUrl?.trimEnd('/') ?: return
        val key = store.deviceKey ?: return
        if (sent.url != url || sent.key != key || !sent.req.shizukuOk) return   // only for the same server and device
        try {
            val off = sent.req.copy(shizukuOk = false)
            withTimeoutOrNull(20_000) { ApiClient(url, key, onRevoked = { onRevoked(key) }).putStatus(off) } ?: return
            lastStatus = SentStatus(url, key, off)
            log("reported Shizuku off to the server")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("couldn't report Shizuku off: ${e.message}")
        }
    }

    /** 401 device_revoked from any of the session's calls or its event stream: no retries, no reconnects. */
    private fun onRevoked(key: String) = AppGraph.revoked(this, key)

    private fun screenOn(): Boolean = runCatching { getSystemService(PowerManager::class.java).isInteractive }.getOrDefault(true)

    private fun versionOf(pkg: String): String? = try {
        packageManager.getPackageInfo(pkg, 0).versionName
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    // ---- status ----

    private fun currentText(): String {
        val e = session?.engine
        return statusText(
            gate.state.value,
            watching = e?.detectedEmulators()?.size ?: 0,
            queued = e?.queuedCount() ?: 0,
            online = session?.online != false,
            signedIn = !store.serverUrl.isNullOrBlank() && !store.deviceKey.isNullOrBlank(),
            revoked = store.revoked,
            moving = e?.serverMoving() == true,
        )
    }

    @Synchronized
    private fun publish() {
        if (destroyed) return   // a cancelled session's last publish must not re-post the notification
        val text = currentText()
        val e = session?.engine
        val counts = e?.itemCounts() ?: emptyMap()
        val next = ServiceSnapshot(
            running = true,
            status = text,
            online = session?.online == true,
            moving = e?.serverMoving() == true,
            emulators = e?.detectedEmulators()?.map { EmulatorInfo(it, counts[it.emulatorId] ?: 0) } ?: emptyList(),
            watchDirs = session?.watchedCount ?: 0,
            live = session?.isLive == true,
            scans = AppGraph.fullScans.get(),
            failedScans = AppGraph.failedScans.get(),
        )
        val prev = AppGraph.snapshot.value
        AppGraph.snapshot.value = next
        if (prev.status != text || !prev.running) notifier.updateStatus(text)
    }
}
