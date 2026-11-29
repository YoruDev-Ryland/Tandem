package dev.tandem.desktop.install

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A notification's buttons, from the service: the running UI (which has the desktop session's environment) acts
 * first; else the command starts in its own transient unit; else (no systemd-run) directly. All fakes.
 */
class NoticeLauncherTest {
    private val asked = mutableListOf<String>()
    private val ran = mutableListOf<List<String>>()
    private val spawned = mutableListOf<List<String>>()

    private fun launcher(uiRunning: Boolean, systemdRun: Int = 0) = NoticeLauncher(
        File("/nonexistent"),
        askShow = { asked += "show"; uiRunning },
        askOpen = { asked += "open $it"; uiRunning },
        run = { ran += it; systemdRun },
        spawn = { spawned += it },
    )

    private val ui = listOf("/home/u/.local/share/tandem/Tandem.AppImage", "ui")
    private val url = "https://tandem.example/games/eden/0100/conflict"

    @Test fun `a running UI is asked over window_sock and nothing is started`() {
        val l = launcher(uiRunning = true)
        l.openWindow(ui)
        l.openUrl(url)
        assertEquals(listOf("show", "open $url"), asked)
        assertTrue(ran.isEmpty())
        assertTrue(spawned.isEmpty())
    }

    @Test fun `with no UI the command runs in its own transient unit`() {
        val l = launcher(uiRunning = false)
        l.openWindow(ui)
        l.openUrl(url)
        val sr = listOf("systemd-run", "--user", "--collect", "--quiet", "--property=ExitType=cgroup")
        assertEquals(listOf(sr + ui, sr + listOf("xdg-open", url)), ran)
        assertTrue(spawned.isEmpty())
    }

    @Test fun `without systemd-run the command starts directly`() {
        val l = launcher(uiRunning = false, systemdRun = 127)
        l.openWindow(ui)
        l.openUrl(url)
        assertEquals(listOf(ui, listOf("xdg-open", url)), spawned)
    }

    @Test fun `only web addresses are opened`() {
        val l = launcher(uiRunning = false)
        l.openUrl("file:///etc/passwd")
        assertTrue(asked.isEmpty() && ran.isEmpty() && spawned.isEmpty())
    }
}
