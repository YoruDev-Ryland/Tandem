package dev.tandem.desktop.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PauseStateTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private val file by lazy { File(tmp.root, "state/pause.json") }

    @Test fun `a pause survives a new instance and ends at its expiry`() {
        PauseState(file) { now }.pause(60 * 60_000L)
        val again = PauseState(file) { now }
        assertTrue(again.isPaused())
        assertEquals(now + 60 * 60_000L, again.untilMillis)
        now += 60 * 60_000L
        assertFalse(again.isPaused())
        assertNull(again.untilMillis)
    }

    @Test fun `resume clears the stored pause`() {
        val p = PauseState(file) { now }
        p.pause(10_000)
        p.resume()
        assertFalse(p.isPaused())
        assertFalse(PauseState(file) { now }.isPaused())
    }

    @Test fun `an unreadable pause file means not paused`() {
        file.parentFile.mkdirs()
        file.writeText("{not json")
        assertFalse(PauseState(file) { now }.isPaused())
    }
}
