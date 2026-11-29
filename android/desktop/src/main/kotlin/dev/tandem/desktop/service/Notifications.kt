package dev.tandem.desktop.service

import dev.tandem.app.sync.WaitingDelivery
import org.freedesktop.dbus.annotations.DBusInterfaceName
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.DBusInterface
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

const val REVOKED_TITLE = "This PC was removed from Tandem"
const val REVOKED_BODY = "Tandem stopped syncing here. Open Tandem to sign in again or pair this PC."
const val SIGNED_OUT_TITLE = "Tandem isn't signed in"
const val SIGNED_OUT_BODY = "Saves on this PC aren't syncing. Open Tandem to sign in or pair this PC."
const val UNREACHABLE_TITLE = "Can't reach the Tandem server"
const val UNREACHABLE_BODY = "For 30 minutes now. Saves stay on this PC and sync once the server answers."

/** One desktop notification. [id] is stable per subject, so a repeat replaces instead of stacking. */
data class Notice(val id: String, val title: String, val body: String, val action: Action? = null, val webPath: String? = null) {
    /** The button on the notification; [key] is the D-Bus action key. */
    enum class Action(val key: String, val label: String) {
        OpenTandem("open", "Open Tandem"),
        ChooseInWeb("choose", "Choose in web UI"),
    }
}

/** Shows a notification. Throws when it wasn't shown (no notification daemon yet, at login). */
fun interface Notifications {
    fun show(n: Notice)
}

/** Hands a notice over and tells [done], maybe later and on another thread, whether it was shown. */
fun interface NoticeSender {
    fun send(n: Notice, done: (shown: Boolean) -> Unit)
}

/**
 * Hands each notice to [delegate] on one background thread, in order, so a caller never waits on the notification
 * daemon (a D-Bus call can block for its whole timeout). [send] reports whether it was shown; [show] drops failures.
 */
class AsyncNotifications(private val delegate: Notifications, private val log: (String) -> Unit = {}) : Notifications, NoticeSender, AutoCloseable {
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "tandem-notify").apply { isDaemon = true }
    }

    override fun show(n: Notice) = send(n) {}

    override fun send(n: Notice, done: (shown: Boolean) -> Unit) {
        try {
            executor.execute {
                val shown = try { delegate.show(n); true } catch (e: Exception) { log("notification not shown: ${e.message}"); false }
                runCatching { done(shown) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // closed: the service is stopping
        }
    }

    /** Waits until every notice handed over so far was passed on (tests); false on timeout. */
    fun awaitIdle(timeoutMillis: Long): Boolean = runCatching {
        executor.submit {}.get(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS); true
    }.getOrDefault(false)

    override fun close() = executor.shutdown()
}

/**
 * What the service tells the user, and only once per subject: each waiting delivery, each open conflict, a revoked
 * device or a missing sign-in, and a server unreachable for 30 minutes (once until it answers again). Nothing for
 * routine syncs. With [enabled] off nothing is shown, but subjects still count as told, so turning it back on doesn't
 * replay old news. A notice that couldn't be shown (no daemon yet at login) isn't told: [retryFailed] (the service's
 * minute tick) sends it again while its subject still applies, up to [MAX_ATTEMPTS] times. Thread-safe.
 */
class NotificationPolicy(private val out: Notifications, private val unreachableMillis: Long = 30 * 60_000L) {
    @Volatile var enabled: Boolean = true

    private val told = LinkedHashSet<String>()   // delivery ids, oldest first (bounded)
    private var waitingNow: Set<String> = emptySet()
    private var conflicts: Set<String> = emptySet()
    private var revokedTold = false
    private var signedOutTold = false
    private var downSince: Long? = null
    private var unreachableTold = false

    private class Failed(val notice: Notice, val attempts: Int, val stillApplies: () -> Boolean)
    /** Notice id -> a notice that wasn't shown, oldest first (bounded). */
    private val failed = LinkedHashMap<String, Failed>()

    /** Sends [n]; one that isn't shown waits for [retryFailed] while [stillApplies] (checked under this lock). */
    private fun send(n: Notice, attempts: Int = 1, stillApplies: () -> Boolean) {
        if (!enabled) return
        val done: (Boolean) -> Unit = { shown -> onSent(n, shown, attempts, stillApplies) }
        val o = out
        if (o is NoticeSender) o.send(n, done)
        else done(try { o.show(n); true } catch (e: Exception) { false })
    }

    @Synchronized
    private fun onSent(n: Notice, shown: Boolean, attempts: Int, stillApplies: () -> Boolean) {
        if (shown) { failed.remove(n.id); return }
        if (attempts >= MAX_ATTEMPTS) { failed.remove(n.id); return }
        failed[n.id] = Failed(n, attempts, stillApplies)
        while (failed.size > MAX_FAILED) failed.remove(failed.keys.first())
    }

    /** Sends again what wasn't shown and still applies. */
    @Synchronized
    fun retryFailed() {
        val due = failed.values.toList()
        failed.clear()
        for (f in due) if (f.stillApplies()) send(f.notice, f.attempts + 1, f.stillApplies)
    }

    /** The session's waiting deliveries: one notice per delivery, ever (a restart republishes the same ids). */
    @Synchronized
    fun waiting(list: List<WaitingDelivery>) {
        waitingNow = list.map { it.deliveryId }.toSet()
        for (w in list) {
            if (!told.add(w.deliveryId)) continue
            if (told.size > MAX_TOLD) told.remove(told.first())
            val game = w.displayName ?: w.gameKey ?: "A save"
            val body = if (w.fromDeviceName != null) "The newer save from ${w.fromDeviceName} is written once ${w.emulatorName} closes."
                else "The newer save is written once ${w.emulatorName} closes."
            val id = w.deliveryId
            send(Notice("waiting:$id", "$game waits for ${w.emulatorName} to close", body, Notice.Action.OpenTandem)) { id in waitingNow }
        }
    }

    /**
     * The open conflicts this PC is part of, by item id. One notice per conflict while it stays open; one that was
     * settled and opens again is news again.
     */
    @Synchronized
    fun needsYou(list: List<Pair<String, NeedsYou>>) {
        for ((itemId, n) in list) {
            if (itemId in conflicts) continue
            send(Notice("conflict:$itemId", "${n.title} has two different saves", "Choose which one to keep in the web UI.",
                Notice.Action.ChooseInWeb, n.webPath)) { itemId in conflicts }
        }
        conflicts = list.map { it.first }.toSet()
    }

    @Synchronized
    fun revoked() {
        if (revokedTold) return
        revokedTold = true
        send(Notice("revoked", REVOKED_TITLE, REVOKED_BODY, Notice.Action.OpenTandem)) { revokedTold }
    }

    @Synchronized
    fun signedOut() {
        if (signedOutTold) return
        signedOutTold = true
        send(Notice("signed-out", SIGNED_OUT_TITLE, SIGNED_OUT_BODY, Notice.Action.OpenTandem)) { signedOutTold }
    }

    /** A sign-in: a later revoke or sign-out is news again. */
    @Synchronized
    fun signedIn() {
        revokedTold = false
        signedOutTold = false
    }

    /**
     * The server event stream at [now]: false (down) starts or continues an outage, true ends it, null (no session,
     * or one that hasn't tried yet) changes nothing. [unreachableMillis] into an outage: one notice.
     */
    @Synchronized
    fun reachability(online: Boolean?, now: Long) {
        when (online) {
            null -> return
            true -> { downSince = null; unreachableTold = false }
            false -> {
                val since = downSince ?: now.also { downSince = it }
                if (!unreachableTold && now - since >= unreachableMillis) {
                    unreachableTold = true
                    send(Notice("unreachable", UNREACHABLE_TITLE, UNREACHABLE_BODY)) { unreachableTold && downSince != null }
                }
            }
        }
    }

    /** Syncing stopped on purpose (paused, signed out): an outage seen so far no longer counts. */
    @Synchronized
    fun forgetOutage() {
        downSince = null
    }

    private companion object {
        const val MAX_TOLD = 1_000
        const val MAX_ATTEMPTS = 10
        const val MAX_FAILED = 50
    }
}

/** The freedesktop notification service (https://specifications.freedesktop.org/notification-spec/). */
@DBusInterfaceName("org.freedesktop.Notifications")
@Suppress("FunctionName")
interface FdoNotifications : DBusInterface {
    fun Notify(
        appName: String, replacesId: UInt32, appIcon: String, summary: String, body: String,
        actions: Array<String>, hints: @JvmSuppressWildcards Map<String, Variant<*>>, expireTimeout: Int,
    ): UInt32

    /** Sent when the user clicks one of a notification's actions. */
    class ActionInvoked(path: String, val id: UInt32, val actionKey: String) : DBusSignal(path, id, actionKey)
}

/**
 * [Notifications] over the session bus. Connects on first use; while the bus can't be reached (no desktop session,
 * Gaming Mode without a notification daemon) [show] throws (the policy retries) and the failure is logged once until
 * a send works.
 * A repeat of a notice id replaces its earlier popup. [onAction] hears the action the user clicked, with its notice.
 */
class DbusNotifications(
    private val log: (String) -> Unit,
    /** Opens the notification service; null: the session bus. */
    private val connect: (() -> FdoNotifications)? = null,
    private val onAction: (Notice) -> Unit = {},
) : Notifications, AutoCloseable {
    private var bus: FdoNotifications? = null
    private var failing = false
    private val shown = HashMap<String, UInt32>()          // notice id -> the daemon's id, for replaces_id
    private val byDaemonId = HashMap<Long, Notice>()

    @Synchronized
    override fun show(n: Notice) {
        try {
            val b = bus ?: (connect?.invoke() ?: sessionBus()).also { bus = it }
            val actions = n.action?.let { arrayOf(it.key, it.label) } ?: emptyArray()
            val id = b.Notify(APP_NAME, shown[n.id] ?: UInt32(0), ICON, n.title, n.body, actions, emptyMap(), -1)
            shown[n.id] = id
            byDaemonId[id.toLong()] = n
            failing = false
        } catch (e: Exception) {
            bus = null
            close()
            if (!failing) log("notification not shown (${e.javaClass.simpleName}: ${e.message})")
            failing = true
            throw java.io.IOException("notification not shown: ${e.message}", e)
        }
    }

    /** The daemon's ActionInvoked for one of ours. */
    internal fun actionInvoked(daemonId: Long, key: String) {
        val n = synchronized(this) { byDaemonId[daemonId] } ?: return
        if (n.action?.key == key) runCatching { onAction(n) }
    }

    @Synchronized
    override fun close() {
        connection?.let { runCatching { it.close() } }
        connection = null
    }

    private var connection: DBusConnection? = null

    private fun sessionBus(): FdoNotifications {
        val c = DBusConnectionBuilder.forSessionBus().build()
        connection = c
        c.addSigHandler(FdoNotifications.ActionInvoked::class.java) { s -> actionInvoked(s.id.toLong(), s.actionKey) }
        return c.getRemoteObject(BUS_NAME, OBJECT_PATH, FdoNotifications::class.java)
    }

    private companion object {
        const val APP_NAME = "Tandem"
        const val ICON = "tandem"
        const val BUS_NAME = "org.freedesktop.Notifications"
        const val OBJECT_PATH = "/org/freedesktop/Notifications"
    }
}
