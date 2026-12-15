package dev.tandem.desktop.update

import dev.tandem.app.update.UpdateStore
import dev.tandem.app.update.releaseJson
import dev.tandem.desktop.ipc.IpcClient
import dev.tandem.desktop.ipc.IpcMessage
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.ipc.IpcServer
import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.ServiceState
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Settings' Check now over a real socket: the service answers in plain words. */
class UpdateHandlerTest {
    private lateinit var root: File
    private lateinit var gh: MockWebServer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val logs = CopyOnWriteArrayList<String>()
    private val applied = CopyOnWriteArrayList<File>()

    @Before fun setUp() {
        root = Files.createTempDirectory(Path.of("/tmp"), "upd").toFile()
        gh = MockWebServer().also { it.start() }
    }

    @After fun tearDown() { scope.cancel(); gh.close(); root.deleteRecursively() }

    private fun ok(bytes: ByteArray) = MockResponse.Builder().code(200).body(okio.Buffer().write(bytes)).build()

    private fun state() = ServiceState(
        signedIn = true, serverUrl = null, deviceName = null, online = null, lastCheckMillis = null, pausedUntilMillis = null,
        revoked = false, needsYou = emptyList(), waiting = emptyList(), recent = emptyList(), emulators = emptyList(),
        settings = DesktopSettings(autoUpdate = false), appVersion = "0.2.0")

    private fun start(): Pair<IpcClient, DesktopUpdater> {
        val dir = File(root, "share/tandem").apply { mkdirs() }
        val u = DesktopUpdater(repo = "o/r", publicKey = keys.public, store = UpdateStore(File(root, "update.json")), dir = dir,
            appVersion = "0.2.0", autoUpdate = { false }, apply = { applied += it },
            latestUrl = gh.url("/latest").toString(), log = { logs += it }, httpsOnly = false, versionOf = { "0.2.1" })
        val server = IpcServer(File(root, "run").toPath(), MutableStateFlow(state()), "0.2.0", { logs += it })
        registerUpdateHandler(server, u, scope)
        scope.launch { server.run() }
        // The service's install loop, cut down: it installs once a ready update is wanted.
        scope.launch { u.installNudges.collect { if (u.wantsInstall()) u.installIfIdle { idleActivity } } }
        val client = IpcClient(server.socket, minBackoffMillis = 20, maxBackoffMillis = 100) { logs += it }
        scope.launch { client.run() }
        val end = System.currentTimeMillis() + 10_000
        while (!client.connected.value) { check(System.currentTimeMillis() < end) { "not connected: $logs" }; Thread.sleep(10) }
        return client to u
    }

    private val idleActivity = dev.tandem.app.service.SyncActivity(emptySet(), 0, emptySet(), 0)

    private fun publish(tag: String) {
        val bytes = "new appimage".toByteArray()
        val sig = Signature.getInstance("Ed25519").apply { initSign(keys.private); update(bytes) }.sign()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        gh.enqueue(ok(releaseJson(tag, """
            {"name": "Tandem-x86_64.AppImage", "size": ${bytes.size}, "browser_download_url": "${gh.url("/a")}"},
            {"name": "Tandem-x86_64.AppImage.sha256", "size": 90, "browser_download_url": "${gh.url("/s")}"},
            {"name": "Tandem-x86_64.AppImage.sig", "size": 64, "browser_download_url": "${gh.url("/g")}"}
        """).toByteArray()))
        if (tag != "v0.2.0") {
            gh.enqueue(ok("$sha  x\n".toByteArray()))
            gh.enqueue(ok(sig))
            gh.enqueue(ok(bytes))
        }
    }

    @Test fun `check now answers up to date`() = runBlocking {
        val (client) = start()
        publish("v0.2.0")
        assertEquals(IpcMessage.UpdateCheck("Up to date (0.2.0)"), client.call(IpcRequest.CheckUpdate))
    }

    @Test fun `check now with a newer release answers updating and installs it, updates off or not`() = runBlocking {
        val (client) = start()
        publish("v0.2.1")
        assertEquals(IpcMessage.UpdateCheck("Updating to 0.2.1…"), client.call(IpcRequest.CheckUpdate))
        val end = System.currentTimeMillis() + 10_000
        while (applied.isEmpty()) { check(System.currentTimeMillis() < end) { "not installed: $logs" }; Thread.sleep(10) }
        assertEquals("new appimage", applied.single().readText())
    }

    @Test fun `check now that can't reach github says so`() = runBlocking {
        val (client) = start()
        gh.enqueue(MockResponse.Builder().code(500).body("{}").build())
        assertEquals(IpcMessage.UpdateCheck("Couldn't check: GitHub answered 500", failed = true), client.call(IpcRequest.CheckUpdate))
        assertTrue(applied.isEmpty())
    }
}
