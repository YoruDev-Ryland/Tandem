package dev.tandem.desktop.install

import dev.tandem.desktop.Command
import dev.tandem.desktop.parseCommand
import dev.tandem.desktop.runService
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LaunchTest {
    private lateinit var root: File

    @Before fun setUp() { root = Files.createTempDirectory(Path.of("/tmp"), "launch").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private val download get() = File(root, "Downloads/Tandem-x86_64.AppImage").apply { parentFile.mkdirs(); if (!exists()) writeText("new") }
    private val installed get() = File(root, "share/tandem/Tandem.AppImage").apply { parentFile.mkdirs(); if (!exists()) writeText("old") }

    @Test fun `newer download offers an upgrade`() {
        assertEquals(Launch.OfferUpgrade("0.3.0"), launchDecision(download, installed, { "0.2.1" }, "0.3.0"))
    }

    @Test fun `older download opens the installed copy`() {
        assertEquals(Launch.OpenInstalled, launchDecision(download, installed, { "0.3.0" }, "0.2.9"))
        assertEquals(Launch.OpenInstalled, launchDecision(download, installed, { "0.3.0" }, "0.3.0"))
        // A dev build can't be ordered against a release: the installed copy wins.
        assertEquals(Launch.OpenInstalled, launchDecision(download, installed, { "0.3.0" }, "dev"))
    }

    @Test fun `an installed copy that can't say its version is offered the download`() {
        assertEquals(Launch.OfferUpgrade("0.3.0"), launchDecision(download, installed, { null }, "0.3.0"))
    }

    @Test fun `the installed copy, no AppImage or nothing installed runs here`() {
        assertEquals(Launch.RunHere, launchDecision(installed, installed, { "0.3.0" }, "0.3.0"))
        assertEquals(Launch.RunHere, launchDecision(null, installed, { "0.3.0" }, "0.1.0"))
        assertEquals(Launch.RunHere, launchDecision(download, File(root, "nothing/Tandem.AppImage"), { null }, "0.1.0"))
    }

    @Test fun `second service exits when the lock is held`() = runBlocking {
        val lockFile = File(root, "run/service.lock")
        val first = ProcessLock.tryAcquire(lockFile)
        assertNotNull(first)
        assertNull("a second lock in the same process is refused too", ProcessLock.tryAcquire(lockFile))
        val logs = mutableListOf<String>()
        var ran = false
        val code = runService(lockFile, { logs += it }) { ran = true; error("must not run") }
        assertEquals(0, code)
        assertFalse(ran)
        assertTrue(logs.toString(), logs.any { it.contains("already running") })
        first!!.close()
        // Free again: the next one runs.
        assertEquals(0, runService(lockFile, { logs += it }) { ran = true })
        assertTrue(ran)
    }

    @Test fun `the service lock records the holder and frees on close`() {
        val lockFile = File(root, "run/service.lock")
        val l = ProcessLock.tryAcquire(lockFile)!!
        assertEquals(ProcessHandle.current().pid(), ProcessLock.holder(lockFile))
        l.close()
        assertNull(ProcessLock.holder(lockFile))
        ProcessLock.tryAcquire(lockFile)!!.close()
    }

    @Test fun `second ui forwards show window`() {
        val dir = File(root, "run")
        val shows = AtomicInteger()
        val first = UiInstance.claim(dir) { shows.incrementAndGet() }
        assertNotNull(first)
        try {
            assertNull(UiInstance.claim(dir) { error("the second must not take over") })
            assertTrue(UiInstance.askToShow(dir))
            val end = System.currentTimeMillis() + 5_000
            while (shows.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals(1, shows.get())
        } finally {
            first!!.close()
        }
        assertFalse("nobody listens once the first has gone", UiInstance.askToShow(dir))
        UiInstance.claim(dir) {}!!.close()
    }

    @Test fun `the stale side of a protocol mismatch`() {
        assertEquals(Stale.Ui, staleSide(serverProtocol = 3, mine = 2))
        assertEquals(Stale.Service, staleSide(serverProtocol = 1, mine = 2))
        assertNull(staleSide(serverProtocol = 2, mine = 2))
    }

    @Test fun `command line`() {
        assertEquals(Command.Ui(tray = false), parseCommand(emptyList()))
        assertEquals(Command.Ui(tray = false), parseCommand(listOf("ui")))
        assertEquals(Command.Ui(tray = true), parseCommand(listOf("ui", "--tray")))
        assertEquals(Command.Service, parseCommand(listOf("service")))
        assertEquals(Command.Version, parseCommand(listOf("--version")))
        assertTrue(parseCommand(listOf("frobnicate")) is Command.Usage)
    }
}
