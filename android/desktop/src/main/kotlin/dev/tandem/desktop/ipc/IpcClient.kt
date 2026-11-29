package dev.tandem.desktop.ipc

import dev.tandem.desktop.service.ServiceState
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** [IpcClient.send] when there is no usable connection (the service isn't running, or speaks another protocol). */
class IpcUnavailableException(message: String) : IOException(message)

/**
 * The tray and window's side of the socket. [run] connects, and reconnects after [minBackoffMillis] doubling up to
 * [maxBackoffMillis]. When the server's hello names a protocol other than [IPC_PROTOCOL] the client stays quiet:
 * [serverProtocol] shows it, [connected] stays false and [send] throws, so the UI can ask for a restart.
 */
class IpcClient(
    private val socket: Path,
    private val minBackoffMillis: Long = 1_000,
    private val maxBackoffMillis: Long = 10_000,
    private val log: (String) -> Unit = ::println,
) {
    private val stateFlow = MutableStateFlow<ServiceState?>(null)
    private val connectedFlow = MutableStateFlow(false)
    private val protocolFlow = MutableStateFlow<Int?>(null)
    @Volatile private var outbound: Channel<String>? = null
    /** The answer the current [call] waits for; completed with null when the connection closes. */
    @Volatile private var pending: CompletableDeferred<IpcMessage?>? = null
    private val calls = Mutex()

    /** The latest state the service sent; kept after a disconnect, null before the first. */
    val state: StateFlow<ServiceState?> get() = stateFlow
    /** True while connected to a service that speaks [IPC_PROTOCOL]. */
    val connected: StateFlow<Boolean> get() = connectedFlow
    /** The protocol in the current connection's hello; null when not connected. */
    val serverProtocol: StateFlow<Int?> get() = protocolFlow

    /** Sends [req]; throws [IpcUnavailableException] when not [connected]. */
    suspend fun send(req: IpcRequest) {
        val out = outbound ?: throw IpcUnavailableException(
            if (protocolFlow.value != null) "The service speaks another protocol" else "The service isn't running")
        try {
            out.send(encodeLine(req))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IpcUnavailableException("The connection closed")
        }
    }

    /**
     * Sends [req] and returns the service's answer: the next message that isn't a state, or null when none comes in
     * [timeoutMillis] (or the connection closes first). Calls take turns, so an answer goes to the call that asked.
     * Throws [IpcUnavailableException] like [send].
     */
    suspend fun call(req: IpcRequest, timeoutMillis: Long = 30_000): IpcMessage? = calls.withLock {
        val answer = CompletableDeferred<IpcMessage?>()
        pending = answer
        try {
            send(req)
            withTimeoutOrNull(timeoutMillis) { answer.await() }
        } finally {
            pending = null
        }
    }

    /** Keeps the connection up until cancelled. */
    suspend fun run(): Nothing {
        var backoff = minBackoffMillis
        while (true) {
            val ch = try {
                runInterruptible(Dispatchers.IO) {
                    SocketChannel.open(StandardProtocolFamily.UNIX).also {
                        try { it.connect(UnixDomainSocketAddress.of(socket)) } catch (e: Throwable) { it.close(); throw e }
                    }
                }
            } catch (e: IOException) {
                null
            }
            if (ch != null) {
                backoff = minBackoffMillis
                session(ch)
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(maxBackoffMillis)
        }
    }

    private suspend fun session(ch: SocketChannel) {
        val out = Channel<String>(64)
        try {
            coroutineScope {
                val scope = this
                launch {
                    try {
                        for (line in out) runInterruptible(Dispatchers.IO) { ch.writeFully(line) }
                    } catch (e: IOException) {
                        runCatching { ch.close() }
                        scope.cancel()
                    }
                }
                val reader = LineReader(ch)
                var greeted = false
                var compatible = false
                try {
                    while (true) {
                        val line = runInterruptible(Dispatchers.IO) { reader.readLine() } ?: break
                        val msg = try {
                            ipcJson.decodeFromString(IpcMessage.serializer(), line)
                        } catch (e: Exception) {
                            if (!greeted) break // not a Tandem service
                            continue            // a message from a newer service: skip it
                        }
                        if (!greeted) {
                            val hello = msg as? IpcMessage.Hello ?: break
                            greeted = true
                            protocolFlow.value = hello.protocol
                            compatible = hello.protocol == IPC_PROTOCOL
                            if (compatible) { outbound = out; connectedFlow.value = true }
                            else log("ipc: the service speaks protocol ${hello.protocol}, this app ${IPC_PROTOCOL}")
                            continue
                        }
                        if (!compatible) continue
                        when (msg) {
                            is IpcMessage.State -> stateFlow.value = msg.state
                            is IpcMessage.Error -> { log("ipc: the service answered ${msg.code}"); pending?.complete(msg) }
                            is IpcMessage.Hello -> {}
                            else -> pending?.complete(msg)
                        }
                    }
                } catch (e: IOException) {
                    // disconnected
                }
                scope.cancel()
            }
        } catch (e: CancellationException) {
            // reconnect, or shutting down (the caller's cancellation resurfaces at the next suspension)
        } finally {
            outbound = null
            pending?.complete(null)
            connectedFlow.value = false
            protocolFlow.value = null
            out.close()
            runCatching { ch.close() }
        }
    }
}
