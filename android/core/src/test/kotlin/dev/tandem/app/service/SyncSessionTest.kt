package dev.tandem.app.service

import dev.tandem.app.fs.Fs
import dev.tandem.app.fs.FsUnavailableException
import dev.tandem.app.fs.LocalFs
import dev.tandem.app.model.DeliveryDto
import dev.tandem.app.model.DeliveryKind
import dev.tandem.app.model.DeliveryList
import dev.tandem.app.model.ItemKind
import dev.tandem.app.model.ManifestEntry
import dev.tandem.app.model.ProtocolJson
import dev.tandem.app.model.ItemKey
import dev.tandem.app.sync.ItemState
import dev.tandem.app.model.Manifests
import dev.tandem.app.modules.ModuleRegistry
import dev.tandem.app.sync.DeliveryApplierOptions
import dev.tandem.app.sync.DeliveryApplierTest
import dev.tandem.app.sync.StateStore
import dev.tandem.app.sync.SyncConfig
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The shared session loop, through a fake host over a temp-dir [LocalFs] and a [MockWebServer]. The session runs on
 * the test's virtual clock; its HTTP calls are real, so [settle] runs what is due now until a condition holds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    /** What happened, in order: requests ("GET /v1/deliveries") and host calls ("watch 1"). */
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val acks: MutableList<String> = Collections.synchronizedList(mutableListOf())
    @Volatile private var deliveries: List<DeliveryDto> = emptyList()
    private val blobs = HashMap<String, ByteArray>()

    private val root by lazy { tmp.newFolder("emu").path }
    private val store by lazy { StateStore(File(tmp.root, "state.json")) }
    private val module by lazy { DeliveryApplierTest.FakeModule(root) }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                events += "${request.method} $path"
                fun json(s: String) = MockResponse.Builder().code(200).body(s).build()
                return when {
                    path == "/v1/events" -> MockResponse.Builder().code(503).build()   // the stream stays down
                    path == "/v1/deliveries" -> json(ProtocolJson.encodeToString(DeliveryList.serializer(), DeliveryList(deliveries)))
                    path.startsWith("/v1/deliveries/") && path.endsWith("/ack") -> {
                        acks += path.removePrefix("/v1/deliveries/").removeSuffix("/ack") + " " + request.body!!.utf8()
                        json("")
                    }
                    path.startsWith("/v1/blobs/") && request.method == "GET" ->
                        blobs[path.removePrefix("/v1/blobs/")]?.let { MockResponse.Builder().code(200).body(Buffer().write(it)).build() }
                            ?: MockResponse.Builder().code(404).body("""{"code":"blob_not_found","message":"no"}""").build()
                    path == "/v1/blobs/missing" || path == "/v1/saves/missing" -> json("""{"missing":[]}""")
                    path.startsWith("/v1/devices/me/installs/") -> json("{}")
                    path == "/v1/vault" -> json("[]")
                    path == "/v1/saves/upload" -> json("""{"status":"Accepted","itemId":"i1","versionId":"v-up","headVersionId":"v-up"}""")
                    else -> json("")
                }
            }
        }
        server.start()
    }

    @After fun tearDown() { server.close() }

    private fun url() = server.url("/").toString().trimEnd('/')

    private inner class FakeHost(override val fs: Fs, private val scope: TestScope) : SessionHost {
        val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())
        @Volatile var publishes = 0
        override fun watch(dirs: List<String>, onChanged: (dir: String) -> Unit) { events += "watch ${dirs.size}" }
        override fun unwatchAll() { events += "unwatch" }
        override fun screenOn() = true
        override fun elapsedRealtime() = scope.testScheduler.currentTime
        override fun log(msg: String) { logs += msg }
        override fun publish() { publishes++ }
        override fun synced() {}
        override fun scanFinished(succeeded: Boolean) { events += "scan $succeeded" }
        override fun statusAccepted(req: dev.tandem.app.model.DeviceStatusRequest) {}
        override fun onRevoked(key: String) {}
        override fun sessionStarted() { events += "session started" }
        override suspend fun installUpdateIfIdle(activity: () -> SyncActivity) {}
        override fun versionOf(pkg: String): String? = null
        override val rescans = RescanSlot(scope.backgroundScope)
        val uploads: MutableList<dev.tandem.app.sync.UploadedItem> = Collections.synchronizedList(mutableListOf())
        val applies: MutableList<dev.tandem.app.sync.ReceivedDelivery> = Collections.synchronizedList(mutableListOf())
        override fun uploaded(item: dev.tandem.app.sync.UploadedItem) { uploads += item }
        override fun applied(delivery: dev.tandem.app.sync.ReceivedDelivery) { applies += delivery }
    }

    private fun session(host: SessionHost, applier: DeliveryApplierOptions = DeliveryApplierOptions()) = SyncSession(
        host, store, ModuleRegistry(listOf(module)), url(), "key", appVersion = "test",
        shizukuOk = { true }, onConflict = {}, alert = {}, cacheDir = tmp.newFolder(), platform = "android",
        sessionFlows = SessionFlows(), applier = applier,
    )

    private fun fs() = LocalFs().apply { packages.add("com.fake.emu") }

    /** Runs what is due on the virtual clock (and the HTTP answers as they arrive) until [cond] holds. */
    private fun TestScope.settle(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            testScheduler.runCurrent()
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what; events: $events")
            Thread.sleep(5)
        }
        testScheduler.runCurrent()
    }

    private fun count(e: String) = synchronized(events) { events.count { it == e } }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun saveDelivery(id: String, game: String, file: String, text: String): DeliveryDto {
        val b = text.toByteArray()
        blobs[sha(b)] = b
        return DeliveryDto(id, DeliveryKind.Save, "item-$game", "v-$id", null, "fake", game, ItemKind.Save, "", "core1",
            listOf(ManifestEntry(file, sha(b), b.size.toLong())))
    }

    private fun autoApply(on: Boolean) {
        store.settings = store.settings.copy(autoApply = on)
    }

    @Test fun initial_full_scan_runs_before_the_queue_starts() = runTest {
        autoApply(true)   // the session start queues an apply: its GET /v1/deliveries comes from the queue
        val s = session(FakeHost(fs(), this))
        backgroundScope.launch { s.run() }
        settle("the first apply") { count("GET /v1/deliveries") >= 1 }
        val ev = synchronized(events) { events.toList() }
        val scanned = ev.indexOf("scan true")
        val watched = ev.indexOf("watch 1")
        val firstApply = ev.indexOf("GET /v1/deliveries")
        assertTrue("scan finished before the apply: $ev", scanned in 0 until firstApply)
        assertTrue("watching before the apply: $ev", watched in 0 until firstApply)
        assertTrue("session started after the scan: $ev", ev.indexOf("session started") > scanned)
        assertTrue(s.isLive)
    }

    @Test fun an_apply_waits_while_the_emulator_runs_and_runs_after_exit() = runTest {
        autoApply(false)
        deliveries = listOf(saveDelivery("d1", "G2", "a.sav", "new"))
        val fs = fs().apply { alive.add("com.fake.emu") }
        val s = session(FakeHost(fs, this))
        backgroundScope.launch { s.run() }
        settle("the session") { s.isLive }
        assertTrue(s.requestApply())
        settle("the held apply") { count("GET /v1/deliveries") >= 1 && s.activity()?.awaitingExit == setOf("fake") }
        assertTrue("nothing acked while it runs", acks.isEmpty())
        assertFalse(File(root, "saves/G2/a.sav").exists())

        // A monitor sees it running, the next sees it closed: the apply finishes.
        testScheduler.advanceTimeBy(SyncConfig.monitorMillis + 1)
        settle("a monitor while running") { true }
        fs.alive.clear()
        testScheduler.advanceTimeBy(SyncConfig.monitorMillis + 1)
        settle("the apply after exit") { acks.isNotEmpty() && s.activity()?.awaitingExit?.isEmpty() == true }
        assertTrue(acks.single(), acks.single().startsWith("d1 ") && "Applied" in acks.single())
        assertEquals("new", File(root, "saves/G2/a.sav").readText())
    }

    @Test fun the_host_hears_each_upload_and_each_immediate_apply() = runTest {
        autoApply(true)
        File(root, "saves/G1").mkdirs()
        File(root, "saves/G1/a.sav").apply { writeText("mine"); setLastModified(System.currentTimeMillis() - 3_600_000) }
        deliveries = listOf(saveDelivery("d1", "G2", "a.sav", "theirs").copy(fromDeviceName = "Thor"))
        val host = FakeHost(fs(), this)
        val s = session(host)
        backgroundScope.launch { s.run() }
        settle("the upload and the apply") { host.uploads.isNotEmpty() && host.applies.isNotEmpty() }
        val up = host.uploads.single()
        assertEquals("fake" to "G1", up.emulatorId to up.gameKey)
        assertEquals("Game G1", up.displayName)
        val ap = host.applies.single()
        assertEquals("d1" to "Thor", ap.deliveryId to ap.fromDeviceName)
        assertEquals("theirs", File(root, "saves/G2/a.sav").readText())
    }

    @Test fun stream_down_falls_back_to_polling() = runTest {
        autoApply(true)
        val s = session(FakeHost(fs(), this))
        backgroundScope.launch { s.run() }
        settle("the session start's apply") { count("GET /v1/deliveries") == 1 && s.online == false }
        testScheduler.advanceTimeBy(SyncConfig.pollMillis - 1_000)
        settle("nothing more") { true }
        assertEquals(1, count("GET /v1/deliveries"))
        // The stream is down, so every poll tick polls (a healthy stream polls only every pollFallbackMillis).
        testScheduler.advanceTimeBy(2_000)
        settle("the first poll") { count("GET /v1/deliveries") == 2 }
        testScheduler.advanceTimeBy(SyncConfig.pollMillis)
        settle("the second poll") { count("GET /v1/deliveries") == 3 }
        assertTrue(SyncConfig.pollMillis * 2 < SyncConfig.pollFallbackMillis)
    }

    @Test fun fs_unavailable_ends_run() = runTest {
        val dead = object : LocalFs() {
            override fun installedPackages(): Set<String> = throw FsUnavailableException("shell died")
        }
        val s = session(FakeHost(dead, this))
        val r = async { runCatching { s.run() } }
        settle("the session to end") { r.isCompleted }
        val e = r.await().exceptionOrNull()
        assertTrue("$e", e is FsUnavailableException)
        assertFalse(s.isLive)
    }

    @Test fun backups_go_under_the_configured_root() = runTest {
        autoApply(true)
        File(root, "saves/G2").mkdirs()
        File(root, "saves/G2/a.sav").apply { writeText("old"); setLastModified(5_000) }
        val dir = "$root/saves/G2"
        val h = Manifests.hash(Manifests.build(LocalFs(), dir, listOf("a.sav")))
        store.put(ItemKey.of("fake", "Save", "G2", "", ""), ItemState("old", h, h))
        deliveries = listOf(saveDelivery("d1", "G2", "a.sav", "new"))
        val backups = tmp.newFolder("my-backups")
        val s = session(FakeHost(fs(), this), DeliveryApplierOptions(backupsRoot = backups.path))
        backgroundScope.launch { s.run() }
        settle("the apply") { acks.isNotEmpty() }
        assertEquals("new", File(root, "saves/G2/a.sav").readText())
        val saved = backups.walkTopDown().filter { it.isFile }.toList()
        assertEquals(listOf("old"), saved.map { it.readText() })
        assertTrue(saved.single().path, saved.single().path.startsWith("${backups.path}/fake/"))
    }

    @Test fun fs_unavailable_on_a_later_monitor_probe_ends_run() = runTest {
        var broken = false
        val flaky = object : LocalFs() {
            override fun isAnyProcessAlive(pkgs: Collection<String>): Boolean {
                if (broken) throw FsUnavailableException("shell died")
                return super.isAnyProcessAlive(pkgs)
            }
        }.apply { packages.add("com.fake.emu") }
        val host = FakeHost(flaky, this)
        val s = session(host)
        val r = async { runCatching { s.run() } }
        settle("the session") { s.isLive }
        broken = true
        testScheduler.advanceTimeBy(SyncConfig.monitorMillis * 2)
        settle("the session to end") { r.isCompleted }
        assertTrue("${r.await().exceptionOrNull()}", r.await().exceptionOrNull() is FsUnavailableException)
        assertTrue("unwatched: $events", count("unwatch") >= 1)
        assertFalse(s.isLive)
    }
}
