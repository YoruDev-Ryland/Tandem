package dev.tandem.desktop.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UiLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `each start begins a fresh log`() {
        val f = File(tmp.root, "state/ui.log")
        UiLog.open(f, capBytes = 1_000).use { it.line("first run") }
        UiLog.open(f, capBytes = 1_000).use { it.line("second run") }
        val text = f.readText()
        assertTrue(text, text.endsWith("second run\n"))
        assertTrue(text, "first run" !in text)
    }

    @Test fun `stops writing at the cap`() {
        val f = File(tmp.root, "ui.log")
        UiLog.open(f, capBytes = 100).use { log -> repeat(50) { log.line("line $it") } }
        assertTrue(f.length() <= 100)
        assertEquals(f.readLines().size, f.readLines().count { it.contains("line") })
    }
}
