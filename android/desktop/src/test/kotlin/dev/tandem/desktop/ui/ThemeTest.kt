package dev.tandem.desktop.ui

import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    @Test fun `the portal's color-scheme picks the theme, dark when unsure`() {
        assertTrue(colorSchemeIsDark(Variant(UInt32(1))))
        assertFalse(colorSchemeIsDark(Variant(UInt32(2))))
        assertTrue(colorSchemeIsDark(Variant(UInt32(0))))
        // Older portals' Read wraps the value in one more variant.
        assertFalse(colorSchemeIsDark(Variant(Variant(UInt32(2)))))
        assertTrue(colorSchemeIsDark(null))
        assertTrue(colorSchemeIsDark("nonsense"))
    }

    @Test fun `the link follows the client`() {
        assertEquals(Link.Connected, linkOf(true, 1))
        assertEquals(Link.NotConnected, linkOf(false, null))
        assertEquals(Link.Mismatch, linkOf(false, 2))
    }

    @Test fun `addresses are normalised or refused`() {
        assertEquals("http://h:8080", normalizeUrl(" http://h:8080/ "))
        assertEquals(null, normalizeUrl("h:8080"))
        assertEquals(null, normalizeUrl("http://"))
    }
}
