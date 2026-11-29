package dev.tandem.app.service

import dev.tandem.app.fs.Fs
import dev.tandem.app.model.DeviceStatusRequest
import dev.tandem.app.sync.ReceivedDelivery
import dev.tandem.app.sync.UploadedItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What a [SyncSession] needs from the platform it runs on: one host per session (its [fs] is that session's).
 * Android's SyncService is one; the desktop service is another.
 */
interface SessionHost {
    /** The session's file system: Android's shell-backed one, or plain file access on the desktop. */
    val fs: Fs

    /** Watches [dirs], replacing any previous watch; [onChanged] runs on the watcher's thread (bookkeeping only). */
    fun watch(dirs: List<String>, onChanged: (dir: String) -> Unit)
    fun unwatchAll()

    /** Whether someone may be playing (Android: the screen is on); the desktop answers true. */
    fun screenOn(): Boolean

    /** A monotonic clock in ms, for the delivery poll. */
    fun elapsedRealtime(): Long

    fun log(msg: String)

    /** The session's state changed: the host refreshes its status view. */
    fun publish()

    /** A sync reached the server with nothing left failing. */
    fun synced()

    /** A full scan ended: [succeeded] as [scanSucceeded] decides. Called before [synced] for a successful one. */
    fun scanFinished(succeeded: Boolean)

    /** The server accepted [req] while this session was live. */
    fun statusAccepted(req: DeviceStatusRequest)

    /** 401 device_revoked from any of the session's calls or its event stream, for the device key [key]. */
    fun onRevoked(key: String)

    /** The session finished its first scan and starts its loops: the host may check for an app update soon. */
    fun sessionStarted()

    /**
     * Runs in the queue's consumer, so nothing else runs: installs a ready app update unless the session has work in
     * hand. [activity] reads what the session has in hand; the host reads it only once it knows an update wants to
     * install.
     */
    suspend fun installUpdateIfIdle(activity: () -> SyncActivity)

    /** The installed version of [pkg], or null when it has none. */
    fun versionOf(pkg: String): String?

    /** The slot for the one pending rescan (see [RescanSlot]). */
    val rescans: RescanSlot

    /** The server took a new version of a save from this device. Runs in the session's work: keep it cheap. */
    fun uploaded(item: UploadedItem) {}

    /** A delivered save was written here (held back or not). Runs in the session's work: keep it cheap. */
    fun applied(delivery: ReceivedDelivery) {}
}

/**
 * Queues one more full scan after a delay; a scan already pending covers a later request. Android keeps one slot for
 * the whole service (across sessions) on the service's scope.
 */
class RescanSlot(private val scope: CoroutineScope) {
    private var job: Job? = null

    /** Runs [offer] after [ms], unless a rescan is already pending. */
    @Synchronized
    fun after(ms: Long, offer: () -> Unit) {
        if (job?.isActive == true) return
        job = scope.launch {
            delay(ms)
            offer()
        }
    }
}
