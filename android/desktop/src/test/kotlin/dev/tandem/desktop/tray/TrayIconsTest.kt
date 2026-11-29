package dev.tandem.desktop.tray

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TrayIconsTest {
    private val p = IconPalette.Dark
    private val clear = 0

    @Test fun `three sizes for every state`() {
        for (icon in TrayIcon.entries) {
            val sizes = iconPixmaps(icon, p).map { it.size }
            assertEquals(listOf(22, 32, 48), sizes)
            for (px in iconPixmaps(icon, p)) assertEquals(px.size * px.size * 4, px.argb.size)
        }
    }

    @Test fun `the blocks fill and outline as in the mockup`() {
        for (size in ICON_SIZES) {
            val g = blockGeometry(size)
            fun centre(left: Boolean) = (if (left) g.leftX else g.rightX) + g.width / 2 to g.y + g.height / 2
            fun edge(left: Boolean) = (if (left) g.leftX else g.rightX) to g.y + g.height / 2
            fun at(icon: TrayIcon, xy: Pair<Int, Int>) = renderIcon(icon, size, p)[xy.second * size + xy.first]

            assertEquals(p.ink, at(TrayIcon.Synced, centre(true)))
            assertEquals(p.ink, at(TrayIcon.Synced, centre(false)))

            assertEquals(p.ink, at(TrayIcon.Waiting, centre(true)))
            assertEquals(p.wait, at(TrayIcon.Waiting, centre(false)))

            assertEquals(clear, at(TrayIcon.Fault, centre(true)))   // outlined, not filled
            assertEquals(p.ink2, at(TrayIcon.Fault, edge(true)))
            assertEquals(p.fault, at(TrayIcon.Fault, centre(false)))

            assertEquals(clear, at(TrayIcon.Off, centre(true)))
            assertEquals(clear, at(TrayIcon.Off, centre(false)))
            assertEquals(p.ink3, at(TrayIcon.Off, edge(false)))

            // Outside the blocks is see-through, and the mark sits in the middle.
            assertEquals(clear, renderIcon(TrayIcon.Synced, size, p)[0])
            assertEquals(size - (g.rightX + g.width), g.leftX)
        }
    }

    @Test fun `states differ by shape, not only colour`() {
        // The same icons with every colour made one grey must still differ.
        fun mask(icon: TrayIcon) = renderIcon(icon, 22, p).map { it != 0 }
        assertNotEquals(mask(TrayIcon.Synced), mask(TrayIcon.Fault))
        assertNotEquals(mask(TrayIcon.Synced), mask(TrayIcon.Off))
        assertNotEquals(mask(TrayIcon.Fault), mask(TrayIcon.Off))
    }

    @Test fun `pixmaps are ARGB32 in network byte order`() {
        assertArrayEquals(
            byteArrayOf(0xFF.toByte(), 0xF2.toByte(), 0xF0.toByte(), 0x30, 0, 0, 0, 0),
            argbBytes(intArrayOf(0xFFF2F030.toInt(), 0)),
        )
    }
}
