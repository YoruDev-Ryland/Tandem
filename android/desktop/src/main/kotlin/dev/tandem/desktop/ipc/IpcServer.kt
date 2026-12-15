package dev.tandem.desktop.ipc

import dev.tandem.desktop.service.DesktopPaths
import dev.tandem.desktop.service.DesktopService
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * Serves the service's state and commands to the tray and window over a Unix socket in [dir] (`ui.sock`).
 *
 * Each client gets a hello, the current state, and every later state, as JSON lines. Every client has a bounded
 * outgoing queue ([queueSize] lines): one that can't keep up is dropped, so it never holds up the service or the others.
 * A bad line gets an error reply. Request bodies are never logged (setCredentials carries the device key).
 * Requests nobody has a handler for are answered `not_supported`; [on] registers one.
 */
class IpcServer(
    private val dir: Path,
    private val state: StateFlow<dev.tandem.desktop.service.ServiceState>,
    private val appVersion: String,
    private val log: (String) -> Unit = ::println,
    private val maxClients: Int = 16,
    private val queueSize: Int = 64,
) {
    val socket: Path = dir.resolve("ui.sock")

    private val handlers = ConcurrentHashMap<KClass<out IpcRequest>, suspend (IpcRequest) -> IpcMessage?>()
    private val clients = AtomicInteger(0)
    private val boundFlow = MutableStateFlow(false)

    /** True while the socket is listening. */
    val bound: StateFlow<Boolean> get() = boundFlow
    internal val clientCount: Int get() = clients.get()

    /** Registers what answers [type]; a reply it returns is sent to that client. Replaces an earlier handler. */
    fun <T : IpcRequest> on(type: KClass<T>, handler: suspend (T) -> IpcMessage?) {
        @Suppress("UNCHECKED_CAST")
        handlers[type] = handler as suspend (IpcRequest) -> IpcMessage?
    }

    /** Listens until cancelled; throws if the socket folder isn't safe or another service already listens. */
    suspend fun run() = coroutineScope {
        val server = bind()
        boundFlow.value = true
        try {
            while (true) {
                val ch = try {
                    runInterruptible(Dispatchers.IO) { server.accept() }
                } catch (e: IOException) {
                    log("ipc: accept failed (${e.javaClass.simpleName})")
                    delay(200)
                    continue
                }
                if (clients.incrementAndGet() > maxClients) {
                    clients.decrementAndGet(); runCatching { ch.close() }; continue
                }
                launch(Dispatchers.IO) { try { serve(ch) } finally { clients.decrementAndGet() } }
            }
        } finally {
            boundFlow.value = false
            runCatching { server.close() }
            runCatching { Files.deleteIfExists(socket) }
        }
    }

    private fun bind(): ServerSocketChannel {
        prepareSocketDir(dir)
        check(socket.toString().toByteArray().size < 104) { "The socket path is too long for a Unix socket: $socket" }
        if (Files.exists(socket, LinkOption.NOFOLLOW_LINKS)) {
            // A live service answers; a crashed one left only the file.
            val alive = runCatching {
                SocketChannel.open(StandardProtocolFamily.UNIX).use { it.connect(UnixDomainSocketAddress.of(socket)) }
            }.isSuccess
            check(!alive) { "Another Tandem service is already listening on $socket" }
            Files.delete(socket)
        }
        return ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(socket)) }
    }

    private suspend fun serve(ch: SocketChannel) {
        val out = Channel<String>(queueSize)
        try {
            coroutineScope {
                val scope = this
                fun drop(why: String) {
                    log("ipc: dropped a client ($why)")
                    out.close()
                    runCatching { ch.close() }
                    scope.cancel()
                }
                fun offer(m: IpcMessage) {
                    if (out.trySend(encodeLine(m)).isFailure && !out.isClosedForSend) drop("it can't keep up")
                }
                launch {
                    try {
                        for (line in out) runInterruptible(Dispatchers.IO) { ch.writeFully(line) }
                    } catch (e: IOException) {
                        drop("write failed")
                    }
                }
                offer(IpcMessage.Hello(IPC_PROTOCOL, appVersion))
                launch { state.collect { offer(IpcMessage.State(it)) } }

                val reader = LineReader(ch)
                try {
                    while (true) {
                        val line = runInterruptible(Dispatchers.IO) { reader.readLine() } ?: break
                        if (line.isBlank()) continue
                        handle(line, ::offer)
                    }
                } catch (e: LineTooLongException) {
                    offer(IpcMessage.Error("too_large", "request too long"))
                } catch (e: IOException) {
                    // the client went away
                }
                // Let a final error reply out before closing.
                out.close()
                delay(50)
                scope.cancel()
            }
        } catch (e: CancellationException) {
            // dropped or shutting down
        } finally {
            out.close()
            runCatching { ch.close() }
        }
    }

    private suspend fun handle(line: String, reply: (IpcMessage) -> Unit) {
        val req = try {
            ipcJson.decodeFromString(IpcRequest.serializer(), line)
        } catch (e: Exception) {
            // Never the line itself: it may hold the device key.
            log("ipc: malformed request (${line.length} bytes)")
            reply(IpcMessage.Error("bad_request", "not a request this service understands"))
            return
        }
        if (req is IpcRequest.GetState) return reply(IpcMessage.State(state.value))
        val handler = handlers[req::class]
        if (handler == null) return reply(IpcMessage.Error("not_supported", "not available yet"))
        try {
            handler(req)?.let(reply)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("ipc: a ${req::class.simpleName} handler failed (${e.javaClass.simpleName})")
            reply(IpcMessage.Error("internal_error"))
        }
    }
}

/**
 * Creates [dir] 0700 (in one step, so it is never readable by others) or checks the one that exists: it must be a
 * real folder owned by this user that no one else can enter. Throws otherwise, and the service doesn't start.
 */
internal fun prepareSocketDir(dir: Path) {
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
        dir.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        try {
            Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } catch (e: java.nio.file.FileAlreadyExistsException) {
            // created meanwhile: checked below like any existing one
        }
    }
    val a = Files.readAttributes(dir, PosixFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    check(a.isDirectory) { "$dir is not a plain folder" }
    check(ownedByMe(dir)) { "$dir is not owned by this user" }
    check(a.permissions().none { it.name.startsWith("GROUP") || it.name.startsWith("OTHERS") }) {
        "$dir is accessible to other users (${PosixFilePermissions.toString(a.permissions())}); use mode 0700"
    }
}

private fun ownedByMe(dir: Path): Boolean = try {
    val mine = Files.getAttribute(Path.of("/proc/self"), "unix:uid") as Int
    Files.getAttribute(dir, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int == mine
} catch (e: Exception) {
    Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS).name == System.getProperty("user.name")
}

/** The server for [service], with its commands wired; [paths].runtime is the socket folder. Task 11's main runs [IpcServer.run]. */
fun ipcServerFor(service: DesktopService, paths: DesktopPaths, log: (String) -> Unit = ::println): IpcServer =
    IpcServer(paths.runtime.toPath(), service.state, service.state.value.appVersion, log).also { s ->
        s.on(IpcRequest.SyncNow::class) { service.syncNow(); null }
        s.on(IpcRequest.Pause::class) { service.pause(it.millis); null }
        s.on(IpcRequest.Resume::class) { service.resume(); null }
        s.on(IpcRequest.SetCredentials::class) { service.setCredentials(it.url, it.key, it.deviceName, it.deviceId); null }
        s.on(IpcRequest.SignOut::class) { service.signOut(); null }
        s.on(IpcRequest.UpdateSettings::class) { service.updateSettings(it.settings); null }
    }

/** Serves [service] to the UI until cancelled. */
suspend fun serveIpc(service: DesktopService, paths: DesktopPaths): Nothing = ipcServerFor(service, paths).run().let { error("the IPC server returned") }
