package dev.tandem.app.service

import dev.tandem.app.api.ApiClient
import dev.tandem.app.api.EventStream
import dev.tandem.app.api.defaultHttpClient
import dev.tandem.app.fs.FsUnavailableException
import dev.tandem.app.modules.DeviceSettings
import dev.tandem.app.modules.ModuleRegistry
import dev.tandem.app.modules.isEmulatorRunning
import dev.tandem.app.sync.DeliveryApplier
import dev.tandem.app.sync.DeliveryApplierOptions
import dev.tandem.app.sync.LocalBackups
import dev.tandem.app.sync.StateStore
import dev.tandem.app.sync.SyncConfig
import dev.tandem.app.sync.SyncConflict
import dev.tandem.app.sync.SyncEngine
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Whether a full scan counts as done for whoever waits on it: it returned, and no upload is left queued. */
fun scanSucceeded(error: Throwable?, queued: Int): Boolean = error == null && queued == 0

/**
 * One signed-in sync session, the same on every platform: builds the [SyncEngine] and [DeliveryApplier] over the
 * host's file system, runs a full scan, starts watching, and then feeds a single [WorkQueue] from a 1 s ticker, a 5 s
 * process monitor (20 s while the host's screen is off and nothing runs), the server event stream, a delivery poll
 * (every 60 s while the stream is down, else every 5 min) and a 15 min full scan. The queue's one consumer runs the
 * work, so scans, ticks, applies and exit handling never overlap.
 *
 * The host checks sign-in and binds its file system first; [url] and [key] are the signed-in server and device key.
 * Each work item's errors are caught and logged, except [FsUnavailableException] and cancellation, which end [run].
 */
class SyncSession(
    private val host: SessionHost,
    private val store: StateStore,
    private val registry: ModuleRegistry,
    private val url: String,
    private val key: String,
    private val appVersion: String,
    private val shizukuOk: () -> Boolean,
    private val onConflict: (SyncConflict) -> Unit,
    private val alert: (String) -> Unit,
    private val cacheDir: File,
    /** The platform the device reports in its status ("android", "linux"). */
    private val platform: String,
    /** Where the live session publishes waiting, received and running for the UI. */
    private val sessionFlows: SessionFlows,
    /** What the applier may do and where it keeps backups and vault staging; the default is Android's. */
    applier: DeliveryApplierOptions = DeliveryApplierOptions(),
) {
    private val applierOptions = applier
    private companion object {
        const val TICK_MS = 1_000L
        const val FULL_SCAN_MS = 15 * 60_000L
    }

    /** The objects of the running session. */
    private class Live(
        val engine: SyncEngine,
        val applier: DeliveryApplier,
        val queue: WorkQueue<SyncWork>,
        val planner: WorkPlanner,
        val flows: SessionFlows.Token,
        val exits: ExitDetector = ExitDetector(),
        var watched: List<String> = emptyList(),
    )

    /** Set once the first full scan finished, until the session ends. */
    @Volatile private var live: Live? = null

    /** The server event stream; null until the first connect attempt and again once the session ended. */
    @Volatile var online: Boolean? = null
        private set

    /** Whether the session finished its first scan and runs. */
    val isLive: Boolean get() = live != null

    /** The running session's engine, or null when it isn't [isLive]. */
    val engine: SyncEngine? get() = live?.engine

    /** How many dirs the running session watches (0 when it isn't [isLive]). */
    val watchedCount: Int get() = live?.watched?.size ?: 0

    /** Queues [work] in the running session; nothing when it isn't [isLive]. */
    fun offer(work: SyncWork) {
        live?.queue?.offer(work)
    }

    /** "Sync now": queues a full scan. False when the session isn't [isLive]. */
    fun requestScan(): Boolean = live?.let { s -> s.planner.explicitScan().forEach { s.queue.offer(it) } } != null

    /** "Apply deliveries now": queues an asked-for apply. False when the session isn't [isLive]. */
    fun requestApply(): Boolean = live?.let { s -> s.planner.explicitApply().forEach { s.queue.offer(it) } } != null

    /** What the running session has in hand, or null when it isn't [isLive]. */
    fun activity(): SyncActivity? = live?.let(::activityOf)

    private fun activityOf(s: Live) =
        SyncActivity(s.queue.waiting(), s.engine.queuedCount(), s.planner.awaitingExit(), sessionFlows.waiting.value.size)

    /** Runs the session until it is cancelled or its file system goes away. Never returns normally. */
    suspend fun run(): Nothing = coroutineScope {
        val flows = sessionFlows.begin()
        try {
            val api = StatusRecordingApi(ApiClient(url, key, onRevoked = { host.onRevoked(key) }), sessionFlows, flows) {
                host.statusAccepted(it)
            }
            val stored = store.settings
            val s = DeviceSettings(stored.romDirs, stored.overrides, stored.variants)
            val planner = WorkPlanner(stored.autoApply, StoredApplyOnExitFlags(store))
            val engine = SyncEngine(
                host.fs, api, store, registry, s,
                clock = System::currentTimeMillis,   // compared with file mtimes: must be wall-clock time
                log = host::log,
                versionOf = host::versionOf,
                appVersion = appVersion,
                shizukuOk = shizukuOk,
                onConflict = onConflict,
                onSynced = { host.synced() },
                platform = platform,
                onUploaded = host::uploaded,
            )
            val applier = DeliveryApplier(
                host.fs, api, store, registry, engine, alert, s, cacheDir,
                backups = applierOptions.backupsRoot?.let { LocalBackups(it) } ?: LocalBackups(),
                options = applierOptions,
                onWaiting = { sessionFlows.publishWaiting(flows, it) },
                onReceived = { sessionFlows.publishReceived(flows, it, java.time.Instant.now()) },
                log = host::log,
                onApplied = host::applied,
            )
            val sess = Live(engine, applier, WorkQueue(), planner, flows)
            host.log("sync session starting ($url, auto-apply ${if (stored.autoApply) "on" else "off"})")

            // Initial pass before anything else is queued.
            handle(sess, SyncWork.FullScan)
            live = sess
            host.publish()

            fun offer(work: List<SyncWork>) = work.forEach { sess.queue.offer(it) }
            val opens = java.util.concurrent.atomic.AtomicInteger(0)
            val events = EventStream(
                defaultHttpClient(), url, key,
                onDeliveries = { sessionFlows.nudgeDeliveries(flows); offer(planner.deliveriesEvent()) },
                onState = { up ->
                    if (up != online) host.log(if (up) "server events connected" else "server events disconnected")
                    online = up
                    // A reconnect rescans to catch up on what was missed.
                    if (up) offer(planner.streamOpened(reconnect = opens.getAndIncrement() > 0))
                    host.publish()
                },
                onRevoked = { host.onRevoked(key) },
                onStorage = { sess.engine.storageChanged(); offer(planner.storageEvent()); host.publish() },
            )
            // An emulator an asked-for apply waits on may have closed while the service was down: the first monitor
            // that finds it closed finishes the apply as an exit would.
            sess.exits.assumeRunning(planner.awaitingExit())
            try {
                launch { sess.queue.consume { handle(sess, it) } }
                launch { every(TICK_MS) { offer(planner.tick()) } }
                // Slower while nobody plays: the screen off and no emulator running.
                launch {
                    while (true) {
                        delay(monitorDelay(host.screenOn(), sessionFlows.running.value.isNotEmpty()))
                        offer(planner.monitor())
                    }
                }
                // A healthy stream's nudges bring deliveries; the poll then runs only as a slow fallback.
                launch { every(SyncConfig.pollMillis) { offer(planner.pollTick(events.healthy, host.elapsedRealtime())) } }
                launch { every(FULL_SCAN_MS) { offer(planner.periodicScan()) } }
                offer(planner.sessionStarted())
                host.sessionStarted()
                events.start()
                awaitCancellation()
            } finally {
                events.stop()
                online = null
                sess.queue.close()
                runCatching { host.unwatchAll() }
                if (live === sess) live = null
            }
        } finally {
            // This session's knowledge ends with it, and its late writes (blocked calls returning) are dropped.
            sessionFlows.end(flows)
        }
    }

    private suspend fun every(ms: Long, f: () -> Unit) {
        while (true) {
            delay(ms)
            f()
        }
    }

    /** Runs one work item. Everything but [FsUnavailableException] and cancellation is logged and swallowed. */
    private suspend fun handle(s: Live, w: SyncWork) {
        var error: Throwable? = null
        try {
            when (w) {
                SyncWork.FullScan -> {
                    s.engine.fullScan()
                    rewatch(s)
                }
                SyncWork.Tick -> s.engine.tick()
                SyncWork.ApplyAll, SyncWork.ApplyRequested -> {
                    val r = s.applier.applyAll()
                    s.planner.applied(w, r)
                    if (r.reachedServer && r.failed == 0) host.synced()
                    if (r.applied + r.failed + r.waitingForEmulator > 0)
                        host.log("deliveries: ${r.applied} applied, ${r.skipped} skipped, ${r.failed} failed, ${r.waitingForEmulator} waiting")
                }
                SyncWork.Monitor -> monitor(s)
                SyncWork.InstallUpdate -> host.installUpdateIfIdle { activityOf(s) }
            }
        } catch (e: CancellationException) {
            error = e
            throw e
        } catch (e: FsUnavailableException) {
            error = e
            throw e
        } catch (e: Throwable) {
            error = e
            host.log("$w failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            // Whoever waits for a scan hears how it ended: only one that got every upload through is a success.
            if (w == SyncWork.FullScan) {
                val ok = scanSucceeded(error, s.engine.queuedCount())
                host.scanFinished(ok)
                if (ok) host.synced()
                s.planner.afterScan(s.engine.serverMoving())?.let { ms -> host.rescans.after(ms) { s.queue.offer(SyncWork.FullScan) } }
            }
            if (w != SyncWork.Tick && w != SyncWork.Monitor && w != SyncWork.InstallUpdate) host.publish()
        }
    }

    /**
     * Probes each detected emulator, publishes the running set (and reports it to the server when it changed or is
     * due), then on alive -> dead uploads its config and applies what waited for the exit.
     */
    private suspend fun monitor(s: Live) {
        val found = s.engine.detectedEmulators()
        val ids = found.map { it.emulatorId }.toSet()
        s.exits.retain(ids)
        s.applier.retainWaiting(ids)   // an emulator no longer detected holds nothing back
        val running = LinkedHashSet<String>()
        val exited = ArrayList<String>()
        for (d in found) {
            val m = registry.byId(d.emulatorId) ?: continue
            val alive = host.fs.isEmulatorRunning(m, d)   // any variant or sub-process; throws (ends the session) on probe failure
            if (alive) running += d.emulatorId
            if (s.exits.observe(d.emulatorId, alive)) exited += d.emulatorId
        }
        sessionFlows.publishRunning(s.flows, running)
        s.engine.reportRunning(running)
        for (id in exited) {
            host.log("$id exited")
            s.engine.onEmulatorExited(id)
            // Runs in the queue's consumer like any apply; the applier re-checks the process before every write.
            val r = s.planner.exited(id,
                apply = { requested -> s.applier.onEmulatorExited(id, force = requested) },
                forget = { s.applier.forgetWaiting(id) })
            if (r != null && r.applied + r.failed > 0) host.log("$id: ${r.applied} applied, ${r.failed} failed after exit")
            rewatch(s)
            host.publish()
        }
    }

    /** (Re)starts watching when the detected modules' watch dirs changed. Replaces the previous watch. */
    private fun rewatch(s: Live) {
        val dirs = s.engine.allWatchDirs()
        if (dirs == s.watched) return
        host.watch(dirs) { dir -> s.engine.onFsEvent(dir) }   // the watcher's thread: only bookkeeping
        s.watched = dirs
        host.log("watching ${dirs.size} dirs")
    }
}
