package dev.tandem.desktop.service

import dev.tandem.app.sync.WaitingDelivery
import org.freedesktop.dbus.exceptions.DBusException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationsPolicyTest {
    private class Recording : Notifications {
        val sent = mutableListOf<Notice>()
        override fun show(n: Notice) { sent += n }
    }

    private val out = Recording()
    private val policy = NotificationPolicy(out)
    private fun titles() = out.sent.map { it.title }

    private fun waiting(id: String, game: String?, from: String? = "Thor") =
        WaitingDelivery(id, "eden", "Eden", "0100000000010000", game, from)

    @Test fun `waiting delivery notifies once`() {
        policy.waiting(listOf(waiting("d1", "Tears of the Kingdom")))
        policy.waiting(listOf(waiting("d1", "Tears of the Kingdom")))
        policy.waiting(emptyList())
        policy.waiting(listOf(waiting("d1", "Tears of the Kingdom")))   // a new session publishes it again
        assertEquals(listOf("Tears of the Kingdom waits for Eden to close"), titles())
        assertEquals(Notice.Action.OpenTandem, out.sent.single().action)
        assertTrue(out.sent.single().body.contains("Thor"))
    }

    @Test fun `waiting without a title names the game key`() {
        policy.waiting(listOf(waiting("d2", null, from = null)))
        assertEquals("0100000000010000 waits for Eden to close", titles().single())
    }

    @Test fun `conflict notifies once while open, again when it comes back`() {
        val c = NeedsYou("conflict", "Mario Kart 8", "/games/eden/0100/conflict")
        policy.needsYou(listOf("item1" to c))
        policy.needsYou(listOf("item1" to c))
        assertEquals(listOf("Mario Kart 8 has two different saves"), titles())
        assertEquals(Notice.Action.ChooseInWeb, out.sent.single().action)
        assertEquals("/games/eden/0100/conflict", out.sent.single().webPath)
        policy.needsYou(emptyList())
        policy.needsYou(listOf("item1" to c))
        assertEquals(2, out.sent.size)
    }

    @Test fun `revoked notifies once until a sign-in`() {
        policy.revoked(); policy.revoked()
        assertEquals(1, out.sent.size)
        policy.signedIn()
        policy.revoked()
        assertEquals(2, out.sent.size)
        assertEquals(REVOKED_TITLE, out.sent.last().title)
    }

    @Test fun `signed out notifies once`() {
        policy.signedOut(); policy.signedOut()
        assertEquals(listOf(SIGNED_OUT_TITLE), titles())
    }

    @Test fun `unreachable for 30 minutes notifies once and again only after recovery`() {
        val min = 60_000L
        policy.reachability(false, 0)
        policy.reachability(false, 29 * min)
        assertTrue(out.sent.isEmpty())
        policy.reachability(null, 29 * min + 30_000)   // a session restart knows nothing yet: the outage goes on
        policy.reachability(false, 30 * min)
        policy.reachability(false, 90 * min)
        assertEquals(listOf(UNREACHABLE_TITLE), titles())
        policy.reachability(true, 91 * min)
        policy.reachability(false, 92 * min)
        policy.reachability(false, 121 * min)
        assertEquals(1, out.sent.size)
        policy.reachability(false, 122 * min)
        assertEquals(2, out.sent.size)
    }

    @Test fun `a short outage after a long one starts its own 30 minutes`() {
        policy.reachability(false, 0)
        policy.reachability(true, 10 * 60_000L)
        policy.reachability(false, 20 * 60_000L)
        policy.reachability(false, 45 * 60_000L)
        assertTrue(out.sent.isEmpty())
    }

    @Test fun `turned off sends nothing and turning on does not replay`() {
        policy.enabled = false
        policy.waiting(listOf(waiting("d1", "Zelda")))
        policy.revoked()
        assertTrue(out.sent.isEmpty())
        policy.enabled = true
        policy.waiting(listOf(waiting("d1", "Zelda")))
        assertTrue(out.sent.isEmpty())
        policy.waiting(listOf(waiting("d2", "Metroid")))
        assertEquals(listOf("Metroid waits for Eden to close"), titles())
    }

    @Test fun `a missing session bus is logged once and reported to the caller`() {
        val logs = mutableListOf<String>()
        val n = DbusNotifications(log = { logs += it }, connect = { throw DBusException("no bus") })
        assertTrue(runCatching { n.show(Notice("x", "t", "b")) }.isFailure)
        assertTrue(runCatching { n.show(Notice("y", "t", "b")) }.isFailure)
        assertEquals(1, logs.count { it.contains("no bus") })
    }

    /** A daemon that isn't up yet (login): the first [failures] sends fail. */
    private class Flaky(var failures: Int) : Notifications {
        val sent = mutableListOf<Notice>()
        var tries = 0
        override fun show(n: Notice) {
            tries++
            if (failures-- > 0) throw java.io.IOException("no notification daemon yet")
            sent += n
        }
    }

    @Test fun `a notice that failed to send is retried on the next tick, once shown never again`() {
        val flaky = Flaky(failures = 1)
        val p = NotificationPolicy(flaky)
        p.waiting(listOf(waiting("d1", "Metroid")))
        p.revoked()
        assertEquals(listOf(REVOKED_TITLE), flaky.sent.map { it.title })
        p.waiting(listOf(waiting("d1", "Metroid")))   // the same subject before the retry: not sent again yet
        assertEquals(1, flaky.sent.size)
        p.retryFailed()
        assertEquals(listOf(REVOKED_TITLE, "Metroid waits for Eden to close"), flaky.sent.map { it.title })
        p.retryFailed()
        p.waiting(listOf(waiting("d1", "Metroid")))
        assertEquals(2, flaky.sent.size)
    }

    @Test fun `retries are bounded and skip what no longer applies`() {
        val flaky = Flaky(failures = 1_000)
        val p = NotificationPolicy(flaky)
        p.waiting(listOf(waiting("d1", "Metroid")))
        repeat(50) { p.retryFailed() }
        assertTrue("${flaky.tries} tries", flaky.tries in 2..11)
        // A waiting save that was written meanwhile isn't news any more.
        val later = Flaky(failures = 1)
        val q = NotificationPolicy(later)
        q.waiting(listOf(waiting("d2", "Zelda")))
        q.waiting(emptyList())
        q.retryFailed()
        assertTrue(later.sent.isEmpty())
    }
}
