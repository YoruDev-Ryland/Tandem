package dev.tandem.desktop.install

import dev.tandem.desktop.Command
import dev.tandem.desktop.parseCommand
import dev.tandem.desktop.runService
import dev.tandem.desktop.serviceExitCode
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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

    @Test fun `a running ui opens a web address for the service`() {
        val dir = File(root, "run")
        val urls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ui = UiInstance.claim(dir, onOpen = { urls += it }) { error("not a show") }!!
        try {
            val url = "https://tandem.example/games/eden/" + "0100F2C0115B6000".repeat(10) + "/conflict"
            assertTrue(UiInstance.askToOpen(dir, url))
            val end = System.currentTimeMillis() + 5_000
            while (urls.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals(listOf(url), urls)
        } finally {
            ui.close()
        }
        assertFalse(UiInstance.askToOpen(dir, "https://x"))
    }

    @Test fun `an exception escaping the service becomes exit 1, logged`() {
        val logs = mutableListOf<String>()
        assertEquals(1, serviceExitCode({ logs += it }) { runBlocking { throw IllegalStateException("socket bind failed") } })
        assertTrue(logs.toString(), logs.single().contains("IllegalStateException") && logs.single().contains("socket bind failed"))
        assertEquals(0, serviceExitCode({ logs += it }) { 0 })
        assertEquals(1, logs.size)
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

    // ---- the upgrade reaches a running UI ----

    private fun installerFor(home: File, versions: Map<String, String>, spawned: MutableList<List<String>>) = Installer(
        home, download, run = { 0 }, paths = dev.tandem.desktop.service.DesktopPaths(
            File(home, ".local/state/tandem"), File(home, ".local/share/tandem"), File(root, "run"), home),
        spawn = { spawned += it }, versionOf = { f -> versions[f.readText()] }, env = emptyMap())

    @Test fun `a newer download is offered while the installed UI runs, which is told to relaunch`() {
        val home = File(root, "home")
        val spawned = mutableListOf<List<String>>()
        val versions = mapOf("new" to "0.3.0", "old" to "0.2.0")
        val inst = installerFor(home, versions, spawned)
        inst.installed.apply { parentFile.mkdirs(); writeText("old") }
        val relaunches = AtomicInteger()
        val shows = AtomicInteger()
        val running = UiInstance.claim(File(root, "run"), onRelaunch = { relaunches.incrementAndGet() }) { shows.incrementAndGet() }!!
        try {
            val offered = mutableListOf<Pair<String, String?>>()
            val start = UiStart(File(root, "run"), inst, download, "0.3.0", File(root, "run/service.lock"),
                prompt = { v, iv, update, _ -> offered += v to iv; assertNull(update()) }, spawn = { spawned += it })

            assertNull(start.start(trayOnly = false, onRelaunch = {}, onShow = { error("not this one") }))

            assertEquals(listOf("0.3.0" to "0.2.0"), offered)
            assertEquals("new", inst.installed.readText())
            val end = System.currentTimeMillis() + 5_000
            while (relaunches.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals(1, relaunches.get())
            assertEquals(0, shows.get())
            assertTrue("the running UI relaunches itself; nothing else starts a UI: $spawned", spawned.none { "ui" in it })
        } finally {
            running.close()
        }
    }

    @Test fun `keeping the installed copy shows the running UI, or starts it`() {
        val home = File(root, "home")
        val spawned = mutableListOf<List<String>>()
        val inst = installerFor(home, mapOf("new" to "0.3.0", "old" to "0.2.0"), spawned)
        inst.installed.apply { parentFile.mkdirs(); writeText("old") }
        val start = UiStart(File(root, "run"), inst, download, "0.3.0", File(root, "run/service.lock"),
            prompt = { _, _, _, keep -> keep() }, spawn = { spawned += it })
        assertNull(start.start(trayOnly = false, onRelaunch = {}, onShow = {}))
        assertEquals(listOf(listOf(inst.installed.path, "ui")), spawned)

        spawned.clear()
        val shows = AtomicInteger()
        val running = UiInstance.claim(File(root, "run")) { shows.incrementAndGet() }!!
        try {
            assertNull(start.start(trayOnly = false, onRelaunch = {}, onShow = {}))
            val end = System.currentTimeMillis() + 5_000
            while (shows.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals(1, shows.get())
            assertTrue(spawned.isEmpty())
        } finally {
            running.close()
        }
    }

    @Test fun `an older download with the installed UI running just shows it`() {
        val home = File(root, "home")
        val spawned = mutableListOf<List<String>>()
        val inst = installerFor(home, mapOf("new" to "0.1.0", "old" to "0.2.0"), spawned)
        inst.installed.apply { parentFile.mkdirs(); writeText("old") }
        val shows = AtomicInteger()
        val running = UiInstance.claim(File(root, "run")) { shows.incrementAndGet() }!!
        try {
            val start = UiStart(File(root, "run"), inst, download, "0.1.0", File(root, "run/service.lock"),
                prompt = { _, _, _, _ -> error("no prompt for an older download") }, spawn = { spawned += it })
            assertNull(start.start(trayOnly = false, onRelaunch = {}, onShow = {}))
            val end = System.currentTimeMillis() + 5_000
            while (shows.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals(1, shows.get())
            assertTrue(spawned.isEmpty())
        } finally {
            running.close()
        }
    }

    // ---- the first-run service ----

    @Test fun `a failed install restores the first-run service and says why`() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val started = AtomicInteger()
        val first = FirstRunService({ started.incrementAndGet(); scope.launch { kotlinx.coroutines.awaitCancellation() } })
        first.start()
        val connected = kotlinx.coroutines.flow.MutableStateFlow(false)
        val e = runCatching { first.finish(connected) { throw java.io.IOException("disk full") } }.exceptionOrNull()
        assertEquals("disk full", e?.message)
        assertEquals(2, started.get())
        assertTrue(first.job!!.isActive)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    @Test fun `a first-run service that won't stop fails Finish instead of hanging`() = runBlocking {
        val stuck = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.delay(60_000) }
        }
        val first = FirstRunService({ stuck }, stopTimeoutMillis = 200)
        first.start()
        var installed = false
        val e = runCatching { first.finish(kotlinx.coroutines.flow.MutableStateFlow(false)) { installed = true } }.exceptionOrNull()
        assertEquals("the setup service didn't stop", e?.message)
        assertFalse(installed)
    }

    @Test fun `finish hands over once the installed service answers`() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val first = FirstRunService({ scope.launch { kotlinx.coroutines.awaitCancellation() } })
        first.start()
        val connected = kotlinx.coroutines.flow.MutableStateFlow(true)
        first.finish(connected) { connected.value = true }
        assertNull(first.job)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
    }

    // ---- locks this process holds ----

    @Test fun `probing a lock this process holds keeps the OS lock`() {
        val lockFile = File(root, "run/service.lock")
        val l = ProcessLock.tryAcquire(lockFile)!!
        try {
            repeat(3) {
                assertNull(ProcessLock.tryAcquire(lockFile))
                assertEquals(ProcessHandle.current().pid(), ProcessLock.holder(lockFile))
            }
            val ino = java.nio.file.Files.getAttribute(lockFile.toPath(), "unix:ino") as Long
            val me = ProcessHandle.current().pid()
            val held = File("/proc/locks").readLines().any { line ->
                val f = line.split(Regex("\\s+"))
                f.contains("POSIX") && f.contains(me.toString()) && f.any { it.endsWith(":$ino") }
            }
            assertTrue("the kernel still lists our lock on $lockFile", held)
        } finally {
            l.close()
        }
    }

    @Test fun `setup run from a download hands over to the installed copy`() {
        assertTrue(handsOverAfterSetup(download, installed))
        assertFalse(handsOverAfterSetup(installed, installed))
        assertFalse(handsOverAfterSetup(null, installed))     // a dev run: nothing installed to hand to
    }

    @Test fun `a detached start leaves the terminal's session`() {
        assertEquals(listOf("setsid", "-f", "/x/Tandem.AppImage", "ui"), detachedCommand(listOf("/x/Tandem.AppImage", "ui"), hasSetsid = true))
        assertEquals(listOf("nohup", "/x/Tandem.AppImage", "ui"), detachedCommand(listOf("/x/Tandem.AppImage", "ui"), hasSetsid = false))
    }
}
