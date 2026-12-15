package dev.tandem.desktop.tray

import dev.tandem.desktop.service.NeedsYou
import dev.tandem.desktop.ui.Fx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the tray tells the host after each update (SniTray.update sends exactly [signalsFor]). */
class TraySignalsTest {
    private fun model(s: dev.tandem.desktop.service.ServiceState) = trayModel(s, true, now = Fx.now, zone = Fx.zone)

    private val synced = model(Fx.synced())
    private val fault = model(Fx.synced().copy(needsYou = listOf(NeedsYou("conflict", "A", "/a"))))

    @Test fun `a new mark refreshes the attention icon too`() {
        // Registered as Synced, then a conflict: the host shows AttentionIconPixmap under NeedsAttention, so it must re-read it.
        val toFault = signalsFor(synced, fault)
        assertTrue(SniSignal.NewIcon in toFault)
        assertTrue(SniSignal.NewAttentionIcon in toFault)
        assertTrue(SniSignal.NewStatus in toFault)
        assertEquals("NeedsAttention", sniStatus(fault.icon))

        val back = signalsFor(fault, synced)
        assertTrue(SniSignal.NewIcon in back && SniSignal.NewAttentionIcon in back)
        assertEquals("Active", sniStatus(synced.icon))

        // Every icon change, both ways round.
        for (a in TrayIcon.entries) for (b in TrayIcon.entries) if (a != b) {
            val sig = signalsFor(synced.copy(icon = a), synced.copy(icon = b))
            assertTrue("$a -> $b", sig.containsAll(ICON_SIGNALS))
        }
        // A theme change sends the same pair.
        assertEquals(listOf(SniSignal.NewIcon, SniSignal.NewAttentionIcon), ICON_SIGNALS)
    }

    @Test fun `the first update announces everything, an unchanged one nothing`() {
        assertTrue(signalsFor(null, synced).containsAll(SniSignal.entries))
        assertEquals(emptyList<SniSignal>(), signalsFor(synced, synced.copy()))
        val tick = model(Fx.synced().copy(lastCheckMillis = Fx.now - 5 * 60_000))
        val sig = signalsFor(synced, tick)
        assertEquals(listOf(SniSignal.LayoutUpdated, SniSignal.NewToolTip), sig)
        assertFalse(SniSignal.NewAttentionIcon in sig)
    }
}
