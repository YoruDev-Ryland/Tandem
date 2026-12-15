package dev.tandem.desktop.service

import dev.tandem.app.api.ApiClient
import dev.tandem.app.model.DeliveryDto
import dev.tandem.app.model.DeliveryKind
import dev.tandem.app.model.DeliveryList
import dev.tandem.app.model.ItemKind
import dev.tandem.app.model.ManifestEntry
import dev.tandem.app.model.ProtocolJson
import dev.tandem.app.sync.DeliveryApplier
import dev.tandem.desktop.fs.LinuxFs
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The desktop service end to end: a real [DesktopService] over temp XDG folders, a fake /proc and a [MockWebServer].
 * It runs on the test's virtual clock; HTTP is real, so [settle] runs what is due until a condition holds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopServiceTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val acks: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val statuses: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile private var deliveries: List<DeliveryDto> = emptyList()
    @Volatile private var revoked = false
    private val blobs = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val uploads: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val home by lazy { tmp.newFolder("home") }
    private val paths by lazy {
        DesktopPaths(File(tmp.root, "state/tandem"), File(tmp.root, "data/tandem"), File(tmp.root, "run/tandem"), home,
            dataHome = File(home, ".local/share"), configHome = File(home, ".config"))
    }
    private val proc by lazy { tmp.newFolder("proc") }
    private val notices: MutableList<Notice> = Collections.synchronizedList(mutableListOf())
    private val notifier = object : Notifications { override fun show(n: Notice) { notices += n } }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                requests += "${request.method} $path"
                fun json(s: String) = MockResponse.Builder().code(200).body(s).build()
                if (revoked) return MockResponse.Builder().code(401).body("""{"code":"device_revoked","message":"removed"}""").build()
                return when {
                    path == "/v1/events" -> MockResponse.Builder().code(503).build()
                    path == "/v1/devices/me/status" -> { statuses += request.body!!.utf8(); json("") }
                    path == "/v1/deliveries" -> json(ProtocolJson.encodeToString(DeliveryList.serializer(), DeliveryList(deliveries)))
                    path.startsWith("/v1/deliveries/") && path.endsWith("/ack") -> {
                        acks += path.removePrefix("/v1/deliveries/").removeSuffix("/ack") + " " + request.body!!.utf8()
                        json("")
                    }
                    path == "/v1/blobs/missing" || path == "/v1/saves/missing" -> json("""{"missing":[]}""")
                    path.startsWith("/v1/blobs/") && request.method == "GET" ->
                        blobs[path.removePrefix("/v1/blobs/")]?.let { MockResponse.Builder().code(200).body(okio.Buffer().write(it)).build() }
                            ?: MockResponse.Builder().code(404).body("""{"code":"blob_not_found","message":"no"}""").build()
                    path == "/v1/saves/upload" -> { uploads += request.body!!.utf8(); json("""{"status":"Accepted","itemId":"i1","versionId":"v-up","headVersionId":"v-up"}""") }
                    path.startsWith("/v1/devices/me/installs/") -> json("{}")
                    path == "/v1/devices/me" -> json("""{"id":"dev-pc","name":"Desk","platform":"linux","isCurrent":true}""")
                    path == "/v1/web/conflicts" -> json("[]")
                    else -> json("")
                }
            }
        }
        server.start()
    }

    @After fun tearDown() { server.close() }

    private fun url() = server.url("/").toString().trimEnd('/')

    private fun TestScope.service() = DesktopService(
        paths, api = { u, k -> ApiClient(u, k) }, fs = LinuxFs(proc), notifier = notifier,
        clock = { BASE + testScheduler.currentTime }, elapsed = { testScheduler.currentTime },
    )

    /** Eden installed the XDG way; [running] puts an `eden` process in the fake /proc. */
    private fun eden(running: Boolean) {
        File(paths.dataHome, "eden/nand").mkdirs()
        if (running) File(proc, "4242").apply { mkdirs() }.resolve("comm").writeText("eden\n")
    }

    private fun TestScope.settle(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            testScheduler.runCurrent()
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what; requests: $requests")
            Thread.sleep(5)
        }
        testScheduler.runCurrent()
    }

    /** Lets in-flight HTTP finish without moving the virtual clock. */
    private fun TestScope.drain() {
        repeat(20) { testScheduler.runCurrent(); Thread.sleep(10) }
    }

    private fun count(r: String) = synchronized(requests) { requests.count { it == r } }

    @Test fun `an update step that throws leaves the service syncing`() = runTest {
        eden(running = false)
        val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val updater = dev.tandem.desktop.update.DesktopUpdater(
            repo = "o/r",
            publicKey = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public,
            store = dev.tandem.app.update.UpdateStore(File(tmp.root, "update.json")),
            dir = tmp.newFolder("install"),
            appVersion = "0.2.0",
            autoUpdate = { throw IllegalStateException("settings unreadable") },   // every check and install asks this first
            apply = { error("never") },
            latestUrl = url() + "/latest",
        )
        val s = DesktopService(paths, api = { u, k -> ApiClient(u, k) }, fs = LinuxFs(proc), notifier = notifier,
            clock = { BASE + testScheduler.currentTime }, elapsed = { testScheduler.currentTime }, log = { logs += it },
            updater = updater, installPollMillis = 1_000)
        s.setCredentials(url(), "k", "Desk")
        backgroundScope.launch { s.run() }
        settle("the first full scan's status") { count("PUT /v1/devices/me/status") >= 1 }
        settle("the update step failed and was logged") { logs.any { it.startsWith("update check failed: IllegalStateException") } }
        // Still syncing afterwards: the next status goes out on its own schedule.
        val before = count("PUT /v1/devices/me/status")
        repeat(20) { testScheduler.advanceTimeBy(60_000); drain() }
        assertTrue("status after the failure: $requests", count("PUT /v1/devices/me/status") > before || count("GET /v1/deliveries") > 1)
        assertTrue(logs.toString(), logs.none { it.startsWith("session failed") })
    }

    @Test fun `key file is written with mode 0600`() = runTest {
        val s = service()
        s.setCredentials(url(), "secret-device-key", "Desk")
        val key = File(paths.state, "device.key")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key.toPath())))
        assertEquals("secret-device-key", key.readText())
        assertFalse("the key stays out of state.json", File(paths.state, "state.json").readText().contains("secret-device-key"))
        assertTrue(s.state.value.signedIn)
        assertEquals("Desk", s.state.value.deviceName)
        // a second sign-in replaces it, still 0600
        s.setCredentials(url(), "another-key", "Desk")
        assertEquals("another-key", key.readText())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key.toPath())))
    }

    @Test fun `paused across a restart stays paused until expiry, then scans`() = runTest {
        service().apply { setCredentials(url(), "k", "Desk"); pause(HOUR) }
        val s = service()   // a restart: a new service over the same folders
        assertTrue(s.state.value.pausedUntilMillis != null)
        backgroundScope.launch { s.run() }
        testScheduler.advanceTimeBy(HOUR - 60_000)
        drain()
        assertEquals("nothing reaches the server while paused: $requests", 0, requests.size)
        testScheduler.advanceTimeBy(2 * 60_000)
        settle("the first full scan's status") { count("PUT /v1/devices/me/status") >= 1 }
        assertEquals(null, s.state.value.pausedUntilMillis)
        assertFalse(File(paths.state, "pause.json").exists())
    }

    @Test fun `revoked stops the session and notifies once`() = runTest {
        eden(running = false)
        revoked = true
        val s = service()
        s.setCredentials(url(), "k", "Desk")
        backgroundScope.launch { s.run() }
        settle("revoked") { s.state.value.revoked }
        drain()
        val seen = requests.size
        testScheduler.advanceTimeBy(30 * 60_000)
        drain()
        assertEquals("no calls once revoked: $requests", seen, requests.size)
        s.awaitNotices()
        assertEquals(listOf(REVOKED_TITLE), notices.map { it.title })
    }

    @Test fun `waiting delivery notifies once`() = runTest {
        eden(running = true)
        deliveries = listOf(DeliveryDto("d1", DeliveryKind.Save, "item-1", "v1", null, "eden", "0100F2C0115B6000",
            ItemKind.Save, "", "", listOf(ManifestEntry("save.dat", "a".repeat(64), 1)), fromDeviceName = "Thor"))
        val s = service()
        s.setCredentials(url(), "k", "Desk")
        backgroundScope.launch { s.run() }
        settle("a waiting delivery") { s.state.value.waiting.isNotEmpty() }
        // more polls see it waiting again
        repeat(3) { testScheduler.advanceTimeBy(70_000); drain() }
        assertTrue(s.state.value.emulators.single().running)
        // a new session (here: a resume restarts it) publishes the same delivery again
        val polls = count("GET /v1/deliveries")
        s.resume()
        settle("the next session's apply") { count("GET /v1/deliveries") > polls && s.state.value.waiting.isNotEmpty() }
        s.awaitNotices()
        assertEquals(listOf("0100F2C0115B6000 waits for Eden to close"), notices.map { it.title })
        val w = s.state.value.waiting.single()
        assertEquals("Thor", w.fromDevice)
        assertTrue("${w.sinceMillis}", w.sinceMillis in BASE..BASE + 5_000)
        assertTrue(acks.isEmpty())
    }

    @Test fun `config delivery acked Failed on linux`() = runTest {
        eden(running = false)
        deliveries = listOf(DeliveryDto("c1", DeliveryKind.Config, "bundle-1", "v1", null, "eden",
            manifest = listOf(ManifestEntry("data/qt-config.ini", "b".repeat(64), 1))))
        val s = service()
        s.setCredentials(url(), "k", "Desk")
        backgroundScope.launch { s.run() }
        settle("the ack") { acks.isNotEmpty() }
        val ack = acks.single()
        assertTrue(ack, ack.startsWith("c1 ") && ack.contains("\"Failed\"") && ack.contains(DeliveryApplier.NOT_SUPPORTED))
        assertTrue(statuses.first(), statuses.first().contains("\"platform\":\"linux\""))
    }

    @Test fun `not signed in at start notifies once and runs no session`() = runTest {
        // A PC that was signed in before (and lost it without the user signing out).
        File(paths.state, "signed-in").apply { parentFile.mkdirs(); writeText("1") }
        val s = service()
        backgroundScope.launch { s.run() }
        testScheduler.advanceTimeBy(10 * 60_000)
        drain()
        assertFalse(s.state.value.signedIn)
        s.awaitNotices()
        assertEquals(listOf(SIGNED_OUT_TITLE), notices.map { it.title })
        assertEquals(0, requests.size)
    }

    @Test fun `a PC that was never signed in gets no signed-out notice`() = runTest {
        // First run and setup: the in-process service, then the installed one (a new process) before SetCredentials.
        for (i in 1..2) {
            val s = service()
            val job = backgroundScope.launch { s.run() }
            testScheduler.advanceTimeBy(60_000)
            drain()
            s.awaitNotices()
            job.cancel()
        }
        assertEquals(emptyList<String>(), notices.map { it.title })
    }

    @Test fun `a sign-in marks the PC, and a sign-out the user made unmarks it across restarts`() = runTest {
        val s = service()
        s.setCredentials(url(), "k", "Desk")
        assertTrue(File(paths.state, "signed-in").exists())
        s.signOut()
        assertFalse(File(paths.state, "signed-in").exists())
        val again = service()
        backgroundScope.launch { again.run() }
        testScheduler.advanceTimeBy(60_000)
        drain()
        again.awaitNotices()
        assertEquals(emptyList<String>(), notices.map { it.title })
    }

    @Test fun `recent shows uploads and writes, newest first`() = runTest {
        eden(running = false)
        val profile = File(paths.dataHome, "eden/nand/user/save/0000000000000000/0123456789ABCDEF0123456789ABCDEF")
        File(profile, "0100000000010000/save.dat").apply { parentFile.mkdirs(); writeText("mine"); setLastModified(System.currentTimeMillis() - 3_600_000) }
        val b = "theirs".toByteArray()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        blobs[hash] = b
        deliveries = listOf(DeliveryDto("d1", DeliveryKind.Save, "item-2", "v1", null, "eden", "0100000000020000",
            ItemKind.Save, "", "", listOf(ManifestEntry("save.dat", hash, b.size.toLong())), fromDeviceName = "Thor"))
        val s = service()
        s.setCredentials(url(), "k", "Desk")
        backgroundScope.launch { s.run() }
        settle("both events") { s.state.value.recent.size >= 2 }
        assertEquals(listOf("0100000000020000 arrived from Thor", "0100000000010000 sent to the server"),
            s.state.value.recent.map { it.text })
        assertEquals("theirs", File(profile, "0100000000020000/save.dat").readText())
    }

    @Test fun `a notifier that blocks never holds up sync`() = runTest {
        eden(running = true)
        deliveries = listOf(DeliveryDto("d1", DeliveryKind.Save, "item-1", "v1", null, "eden", "0100F2C0115B6000",
            ItemKind.Save, "", "", listOf(ManifestEntry("save.dat", "a".repeat(64), 1))))
        val gate = java.util.concurrent.CountDownLatch(1)
        val shown = java.util.concurrent.atomic.AtomicInteger()
        val stuck = Notifications { gate.await(20, java.util.concurrent.TimeUnit.SECONDS); shown.incrementAndGet() }   // a daemon that hangs
        val s = DesktopService(paths, { u, k -> ApiClient(u, k) }, LinuxFs(proc), stuck,
            clock = { BASE + testScheduler.currentTime }, elapsed = { testScheduler.currentTime })
        s.setCredentials(url(), "k", "Desk")
        backgroundScope.launch { s.run() }
        settle("a waiting delivery") { s.state.value.waiting.isNotEmpty() }
        val polls = count("GET /v1/deliveries")
        repeat(3) { testScheduler.advanceTimeBy(70_000); drain() }
        assertTrue("polls go on while the notice is stuck", count("GET /v1/deliveries") > polls)
        assertEquals(0, shown.get())
        gate.countDown()
        s.awaitNotices()
        assertEquals(1, shown.get())
    }

    /** One save of game 0100000000010000 under Eden data root [root], an hour old (past the quiet window). */
    private fun saveIn(root: File, text: String) {
        val profile = File(root, "nand/user/save/0000000000000000/0123456789ABCDEF0123456789ABCDEF")
        File(profile, "0100000000010000/save.dat").apply { parentFile.mkdirs(); writeText(text); setLastModified(System.currentTimeMillis() - 3_600_000) }
    }

    /** Runs a first session over XDG Eden until its upload is known with base v-up and the server forgot the sign-in's records. */
    private fun TestScope.firstSessionUploaded(s: DesktopService) {
        eden(running = false)
        saveIn(File(paths.dataHome, "eden"), "xdg save")
        s.setCredentials(url(), "k", "Desk")
        backgroundScope.launch { s.run() }
        settle("the first upload") { uploads.size >= 1 && count("POST /v1/devices/me/forget") >= 1 }
        drain()
        assertFalse(uploads.first(), uploads.first().contains("baseVersionId"))
    }

    @Test fun `changing the Eden folder forgets what this PC knew, so the first upload carries no old base`() = runTest {
        val s = service()
        firstSessionUploaded(s)
        val other = File(tmp.root, "elsewhere/eden").apply { File(this, "nand").mkdirs() }
        saveIn(other, "stale save from another folder")
        s.updateSettings(s.state.value.settings.copy(edenFolder = other.path))
        settle("the new folder's upload") { uploads.size >= 2 }
        val second = uploads[1]
        assertFalse("no base from the old folder: $second", second.contains("v-up"))
        assertFalse("first sync of the new folder: $second", second.contains("baseVersionId"))
        assertTrue("the server forgot again: $requests", count("POST /v1/devices/me/forget") >= 2)
    }

    @Test fun `a detection switch to another Eden install forgets what this PC knew`() = runTest {
        val s = service()
        firstSessionUploaded(s)
        // A Flatpak Eden appears and wins over XDG, with no settings change.
        val flatpak = File(home, ".var/app/dev.eden_emu.eden/data/eden").apply { File(this, "nand").mkdirs() }
        saveIn(flatpak, "stale flatpak save")
        s.syncNow()
        settle("the Flatpak folder's upload") { uploads.size >= 2 }
        val second = uploads[1]
        assertFalse("no base from the XDG folder: $second", second.contains("v-up"))
        assertFalse("first sync of the new folder: $second", second.contains("baseVersionId"))
        assertTrue("the server forgot again: $requests", count("POST /v1/devices/me/forget") >= 2)
        // A restart over the same folders keeps the pin: no further forget.
        val forgets = count("POST /v1/devices/me/forget")
        s.resume()
        drain(); repeat(3) { testScheduler.advanceTimeBy(70_000); drain() }
        assertEquals(forgets, count("POST /v1/devices/me/forget"))
    }

    @Test fun `paths follow XDG with home defaults`() {
        val p = DesktopPaths.fromEnv(mapOf("HOME" to "/home/u", "XDG_STATE_HOME" to "/s", "XDG_RUNTIME_DIR" to "/run/user/1000",
            "XDG_DATA_HOME" to "relative/ignored"))
        assertEquals(File("/s/tandem"), p.state)
        assertEquals(File("/home/u/.local/share/tandem"), p.data)
        assertEquals(File("/run/user/1000/tandem"), p.runtime)
        assertEquals(File("/home/u/.config"), p.configHome)
        assertEquals(File("/home/u/.local/share"), p.dataHome)
    }

    private companion object {
        const val BASE = 1_800_000_000_000L
        const val HOUR = 60 * 60_000L
    }
}
