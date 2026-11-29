package dev.tandem.desktop.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import java.util.concurrent.CountDownLatch
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ThemeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `a theme source that blocks never blocks composition`() {
        val gate = CountDownLatch(1)
        val blocking = object : SystemTheme {
            override fun isDark(): Boolean { gate.await(); return false }
            override fun watch(onChange: (Boolean) -> Unit): AutoCloseable { gate.await(); return AutoCloseable {} }
        }
        rule.setContent {
            val dark by rememberSystemDark(blocking)
            BasicText(if (dark) "dark" else "light")
        }
        // Composed and idle while the portal still hangs: dark until it answers.
        rule.onNodeWithText("dark").assertExists()
        gate.countDown()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("light")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `the portal's switch reaches the window`() {
        var push: ((Boolean) -> Unit)? = null
        val live = object : SystemTheme {
            override fun isDark() = true
            override fun watch(onChange: (Boolean) -> Unit): AutoCloseable { push = onChange; return AutoCloseable {} }
        }
        rule.setContent {
            val dark by rememberSystemDark(live)
            BasicText(if (dark) "dark" else "light")
        }
        rule.waitUntil(5_000) { push != null }
        push!!(false)
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("light")).fetchSemanticsNodes().isNotEmpty() }
    }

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
