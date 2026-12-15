package dev.tandem.desktop.ipc

import dev.tandem.app.api.ApiClient
import dev.tandem.desktop.fs.LinuxFs
import dev.tandem.desktop.service.DesktopPaths
import dev.tandem.desktop.service.DesktopService
import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.Notice
import dev.tandem.desktop.service.Notifications
import dev.tandem.desktop.service.ServiceState
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The socket between the service and the UI, over real Unix sockets in a short /tmp folder (socket paths are limited to about 107 bytes). */
class IpcTest {
    private lateinit var root: Path
    private val jobs = mutableListOf<Job>()
    private val scope = CoroutineScope(Dispatchers.IO)
    private val logs = java.util.Collections.synchronizedList(mutableListOf<String>())

    @Before fun setUp() { root = Files.createTempDirectory(Path.of("/tmp"), "ipc") }

    @After fun tearDown() {
        runBlocking { jobs.forEach { it.cancelAndJoin() } }
        root.toFile().deleteRecursively()
    }

    private fun sample(version: String = "1.0") = ServiceState(
        signedIn = false, serverUrl = null, deviceName = null, online = null, lastCheckMillis = null, pausedUntilMillis = null,
        revoked = false, needsYou = emptyList(), waiting = emptyList(), recent = emptyList(), emulators = emptyList(),
        settings = DesktopSettings(), appVersion = version)

    private fun startServer(state: MutableStateFlow<ServiceState> = MutableStateFlow(sample()), dir: Path = root.resolve("run"),
                            queue: Int = 64): IpcServer {
        val s = IpcServer(dir, state, "1.0", { logs += it }, queueSize = queue)
        jobs += scope.launch { s.run() }
        await("server bound") { s.bound.value }
        return s
    }

    private fun startClient(socket: Path): IpcClient {
        val c = IpcClient(socket, minBackoffMillis = 20, maxBackoffMillis = 100) { logs += it }
        jobs += scope.launch { c.run() }
        return c
    }

    private fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what; log: $logs")
            Thread.sleep(10)
        }
    }

    private fun raw(socket: Path) = SocketChannel.open(StandardProtocolFamily.UNIX).also { it.connect(UnixDomainSocketAddress.of(socket)) }

    @Test fun `client receives hello and state`() {
        val state = MutableStateFlow(sample())
        val server = startServer(state)
        val client = startClient(server.socket)
        await("connected") { client.connected.value && client.state.value != null }
        assertEquals(IPC_PROTOCOL, client.serverProtocol.value)
        assertEquals("1.0", client.state.value!!.appVersion)
        state.value = sample("2.0")
        await("the pushed state") { client.state.value?.appVersion == "2.0" }
        // The line protocol itself, as the brief gives it.
        val ch = raw(server.socket)
        val reader = LineReader(ch)
        assertEquals("""{"type":"hello","protocol":1,"appVersion":"1.0"}""", reader.readLine())
        assertTrue(reader.readLine()!!.startsWith("""{"type":"state","state":{"""))
        ch.close()
    }

    @Test fun `requests reach the service`() {
        val paths = DesktopPaths(File(root.toFile(), "st"), File(root.toFile(), "da"), File(root.toFile(), "run"), File(root.toFile(), "home"))
        val service = DesktopService(
            paths, api = { u, k -> ApiClient(u, k) }, fs = LinuxFs(File(root.toFile(), "proc").also { it.mkdirs() }),
            notifier = object : Notifications { override fun show(n: Notice) {} },
        )
        val server = ipcServerFor(service, paths) { logs += it }
        jobs += scope.launch { server.run() }
        await("server bound") { server.bound.value }
        val client = startClient(server.socket)
        await("connected") { client.connected.value }
        runBlocking {
            client.send(IpcRequest.SetCredentials("http://tandem.test", "k-secret", "Desk", "dev-1"))
            client.send(IpcRequest.UpdateSettings(DesktopSettings(notifications = false)))
            client.send(IpcRequest.Pause(60_000))
        }
        await("service signed in") { service.state.value.signedIn && service.state.value.deviceName == "Desk" }
        await("settings") { !service.state.value.settings.notifications }
        await("paused") { service.state.value.pausedUntilMillis != null }
        await("client sees it") { client.state.value?.pausedUntilMillis != null && client.state.value?.signedIn == true }
        runBlocking { client.send(IpcRequest.Resume); client.send(IpcRequest.SignOut) }
        await("signed out") { !service.state.value.signedIn && service.state.value.pausedUntilMillis == null }
        assertTrue("the key is never logged", logs.none { it.contains("k-secret") })
        assertFalse("toString hides the key", IpcRequest.SetCredentials("u", "k-secret", "n").toString().contains("k-secret"))
    }

    @Test fun `socket dir is 0700`() {
        val server = startServer(dir = root.resolve("x/run"))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(server.socket.parent)))
        assertTrue(Files.exists(server.socket))
    }

    @Test fun `server refuses a socket folder other users can enter`() {
        val dir = Files.createDirectory(root.resolve("open"))
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
        val s = IpcServer(dir, MutableStateFlow(sample()), "1.0")
        try { runBlocking { withTimeout(5_000) { s.run() } }; fail("should refuse") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("0700"))
        }
        assertFalse(Files.exists(dir.resolve("ui.sock")))
    }

    @Test fun `server refuses a symlinked socket folder`() {
        val real = Files.createDirectory(root.resolve("real"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val link = Files.createSymbolicLink(root.resolve("link"), real)
        try { runBlocking { withTimeout(5_000) { IpcServer(link, MutableStateFlow(sample()), "1.0").run() } }; fail("should refuse") }
        catch (e: IllegalStateException) { /* expected */ }
    }

    @Test fun `a stale socket file is replaced and a live service is not`() {
        val dir = root.resolve("run")
        // A crashed service leaves its socket file behind.
        Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { it.bind(UnixDomainSocketAddress.of(dir.resolve("ui.sock"))) }
        assertTrue(Files.exists(dir.resolve("ui.sock")))
        val server = startServer(dir = dir)
        val client = startClient(server.socket)
        await("connected") { client.connected.value }
        val second = IpcServer(dir, MutableStateFlow(sample()), "1.0")
        try { runBlocking { withTimeout(5_000) { second.run() } }; fail("should refuse") } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("already"))
        }
        assertTrue("the live service is untouched", Files.exists(server.socket))
    }

    @Test fun `client reports not connected when no service`() {
        val client = startClient(root.resolve("none.sock"))
        Thread.sleep(300)
        assertFalse(client.connected.value)
        assertNull(client.serverProtocol.value)
        assertNull(client.state.value)
        try { runBlocking { client.send(IpcRequest.SyncNow) }; fail("should not send") } catch (e: IpcUnavailableException) { }
    }

    @Test fun `client reconnects when the service comes back`() {
        val client = startClient(root.resolve("run/ui.sock"))
        Thread.sleep(100)
        assertFalse(client.connected.value)
        startServer()
        await("connected") { client.connected.value }
        runBlocking { jobs.removeLast().cancelAndJoin() } // the service stops
        await("disconnected") { !client.connected.value }
        startServer()
        await("reconnected") { client.connected.value }
    }

    @Test fun `protocol mismatch is visible to the client`() {
        val dir = Files.createDirectory(root.resolve("fake"))
        val sock = dir.resolve("ui.sock")
        val received = java.util.Collections.synchronizedList(mutableListOf<String>())
        val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(sock)) }
        val t = Thread {
            while (true) {
                val ch = try { listener.accept() } catch (e: Exception) { return@Thread }
                ch.writeFully("""{"type":"hello","protocol":2,"appVersion":"9"}""" + "\n")
                ch.writeFully("""{"type":"state","state":{"surprise":true}}""" + "\n")
                Thread { runCatching { val r = LineReader(ch); while (true) received += (r.readLine() ?: break) } }.start()
            }
        }.also { it.isDaemon = true; it.start() }
        try {
            val client = startClient(sock)
            await("protocol seen") { client.serverProtocol.value == 2 }
            assertFalse(client.connected.value)
            assertNull(client.state.value)
            try { runBlocking { client.send(IpcRequest.SyncNow) }; fail("must not send") } catch (e: IpcUnavailableException) { }
            Thread.sleep(100)
            assertTrue(received.isEmpty())
        } finally { listener.close(); t.interrupt() }
    }

    @Test fun `a malformed line gets an error and the connection carries on`() {
        val server = startServer()
        val ch = raw(server.socket)
        val r = LineReader(ch)
        r.readLine(); r.readLine()
        ch.writeFully("not json at all\n")
        ch.writeFully("""{"type":"launchMissiles"}""" + "\n")
        ch.writeFully("""{"type":"setCredentials","url":"u","key":"k-secret"}""" + "\n") // missing deviceName
        repeat(3) { assertTrue(r.readLine()!!.contains(""""code":"bad_request"""")) }
        ch.writeFully("""{"type":"getState"}""" + "\n")
        assertTrue(r.readLine()!!.startsWith("""{"type":"state""""))
        assertTrue("bodies are never logged", logs.none { it.contains("k-secret") || it.contains("not json") })
        // And the server still takes new clients.
        val client = startClient(server.socket)
        await("connected") { client.connected.value }
        ch.close()
    }

    @Test fun `checkUpdate and uninstall are not supported until a handler is registered`() {
        val server = startServer()
        val ch = raw(server.socket)
        val r = LineReader(ch)
        r.readLine(); r.readLine()
        ch.writeFully("""{"type":"checkUpdate"}""" + "\n")
        assertTrue(r.readLine()!!.startsWith("""{"type":"error","code":"not_supported""""))
        server.on(IpcRequest.Uninstall::class) { IpcMessage.Error("later", "handled") }
        ch.writeFully("""{"type":"uninstall"}""" + "\n")
        assertTrue(r.readLine()!!.contains(""""code":"later""""))
        ch.close()
    }

    @Test fun `an oversized line is refused`() {
        val server = startServer()
        val ch = raw(server.socket)
        val r = LineReader(ch)
        r.readLine(); r.readLine()
        ch.writeFully("x".repeat(MAX_LINE_BYTES + 10) + "\n")
        assertTrue(r.readLine()!!.contains("too_large"))
        assertNull(r.readLine()) // then closed
    }

    @Test fun `a client that never reads is dropped and others are unaffected`() {
        val state = MutableStateFlow(sample())
        val server = startServer(state, queue = 8)
        val stuck = raw(server.socket) // never reads
        val client = startClient(server.socket)
        await("both connected") { client.connected.value && server.clientCount == 2 }
        val big = "v".repeat(100_000)
        repeat(100) { state.value = sample("$big$it"); Thread.sleep(20) }
        state.value = sample("final")
        await("the good client still gets updates") { client.state.value?.appVersion == "final" }
        await("the stuck client is gone") { server.clientCount == 1 }
        stuck.close()
    }

    @Test fun `many clients at once`() {
        val state = MutableStateFlow(sample())
        val server = startServer(state)
        val clients = List(5) { startClient(server.socket) }
        await("all connected") { clients.all { it.connected.value } }
        state.value = sample("many")
        await("all see it") { clients.all { it.state.value?.appVersion == "many" } }
    }
}
