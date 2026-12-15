package dev.tandem.desktop.install

import dev.tandem.app.update.ReleaseTag
import dev.tandem.desktop.ipc.prepareSocketDir
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/** What `tandem ui` does about the AppImage it was started from. */
sealed interface Launch {
    /** Carry on in this process. */
    data object RunHere : Launch
    /** A newer download: ask "Update the installed Tandem to [version]?". */
    data class OfferUpgrade(val version: String) : Launch
    /** The same or an older download: start the installed copy's window and exit. */
    data object OpenInstalled : Launch
}

/**
 * [appImage] is `$APPIMAGE` (null when not run from one), [installed] the installed copy. A copy that can't say its
 * version counts as older (it is offered the download, which repairs it); a version that isn't a release ("dev")
 * is never newer than one that is.
 */
fun launchDecision(appImage: File?, installed: File, installedVersion: () -> String?, myVersion: String): Launch {
    if (appImage == null || !installed.isFile) return Launch.RunHere
    if (runCatching { Files.isSameFile(appImage.toPath(), installed.toPath()) }.getOrDefault(false)) return Launch.RunHere
    val theirs = installedVersion() ?: return Launch.OfferUpgrade(myVersion)
    val mine = ReleaseTag.versionCode("v$myVersion") ?: return Launch.OpenInstalled
    val other = ReleaseTag.versionCode("v$theirs") ?: return Launch.OfferUpgrade(myVersion)
    return if (mine > other) Launch.OfferUpgrade(myVersion) else Launch.OpenInstalled
}

/** Which end of a protocol mismatch is out of date. */
enum class Stale { Ui, Service }

/** The side with the lower protocol is the stale one; null when they agree. */
fun staleSide(serverProtocol: Int, mine: Int): Stale? = when {
    serverProtocol > mine -> Stale.Ui
    serverProtocol < mine -> Stale.Service
    else -> null
}

/**
 * An exclusive lock on [file] for the life of this process (or until [close]); the file holds the holder's pid.
 * The file itself stays: removing a lock file races with the next taker.
 *
 * POSIX record locks belong to the process, and closing *any* descriptor of the file drops them. So this process
 * never opens a file whose lock it already holds: [tryAcquire] and [holder] answer those from a per-JVM record.
 */
class ProcessLock private constructor(private val key: String, private val channel: FileChannel, private val lock: FileLock) : AutoCloseable {
    override fun close() {
        synchronized(HELD) {
            if (HELD[key] !== this) return
            HELD.remove(key)
            runCatching { lock.release() }
            runCatching { channel.close() }
        }
    }

    companion object {
        private val HELD = HashMap<String, ProcessLock>()

        private fun keyOf(file: File): String = file.absoluteFile.normalize().path

        /** The lock, or null when another process (or this one) holds it. */
        fun tryAcquire(file: File): ProcessLock? = synchronized(HELD) {
            val key = keyOf(file)
            if (key in HELD) return null
            // A new folder is made 0700: the locks live beside the sockets.
            file.absoluteFile.parentFile?.takeIf { !it.exists() }?.let { prepareSocketDir(it.toPath()) }
            val ch = FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
            val lock = try {
                ch.tryLock()
            } catch (e: OverlappingFileLockException) {
                null
            } catch (e: IOException) {
                null
            }
            if (lock == null) { ch.close(); return null }
            ch.truncate(0)
            ch.write(ByteBuffer.wrap("${ProcessHandle.current().pid()}\n".toByteArray()), 0)
            ch.force(false)
            ProcessLock(key, ch, lock).also { HELD[key] = it }
        }

        /** The pid of whoever holds [file]'s lock now (this process's own when it does); null when nobody does. */
        fun holder(file: File): Long? {
            synchronized(HELD) { if (keyOf(file) in HELD) return ProcessHandle.current().pid() }
            if (!file.isFile) return null
            val free = tryAcquire(file)
            if (free != null) { free.close(); return null }
            return runCatching { file.readText().trim().toLong() }.getOrNull()
        }
    }
}

/**
 * One UI per user: the first `tandem ui` holds `ui.lock` in [dir] and listens on `window.sock` for one-line
 * requests from later starts: `show` (bring up the window) and `relaunch` (the installed copy was upgraded: start
 * it and exit); and from the service: `open <url>` (a notification's "Choose in web UI": the UI runs in the desktop
 * session, so its browser gets the display and lives outside the service's cgroup).
 */
class UiInstance private constructor(
    private val lock: ProcessLock,
    private val server: ServerSocketChannel,
    private val socket: File,
) : AutoCloseable {
    override fun close() {
        runCatching { server.close() }
        runCatching { Files.deleteIfExists(socket.toPath()) }
        lock.close()
    }

    companion object {
        const val SHOW = "show"
        const val RELAUNCH = "relaunch"
        const val OPEN = "open "
        private const val MAX_REQUEST = 4096

        /**
         * This process is the UI; [onShow] and [onRelaunch] (on a background thread) hear later starts, [onOpen] the
         * service's web addresses (http/https only). Null when another UI runs.
         */
        fun claim(dir: File, onRelaunch: () -> Unit = {}, onOpen: (String) -> Unit = {}, onShow: () -> Unit): UiInstance? {
            prepareSocketDir(dir.toPath())
            val lock = ProcessLock.tryAcquire(File(dir, "ui.lock")) ?: return null
            val socket = File(dir, "window.sock")
            val server = try {
                // Holding the lock, any socket file is a dead UI's.
                Files.deleteIfExists(socket.toPath())
                ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(socket.toPath())) }
            } catch (e: IOException) {
                lock.close()
                throw e
            }
            Thread({
                while (true) {
                    val ch = try { server.accept() } catch (e: IOException) { break }
                    try {
                        ch.use {
                            val buf = ByteBuffer.allocate(MAX_REQUEST)
                            while (buf.hasRemaining() && it.read(buf) > 0) if (buf.array().take(buf.position()).contains('\n'.code.toByte())) break
                            val line = String(buf.array(), 0, buf.position()).trim()
                            when {
                                line == SHOW -> onShow()
                                line == RELAUNCH -> onRelaunch()
                                line.startsWith(OPEN) -> line.removePrefix(OPEN).trim().takeIf(::isWebAddress)?.let(onOpen)
                            }
                        }
                    } catch (e: Exception) {
                        // a client that went away; keep listening
                    }
                }
            }, "tandem-window-requests").apply { isDaemon = true }.start()
            return UiInstance(lock, server, socket)
        }

        /** Whether a UI holds the lock in [dir]. */
        fun isRunning(dir: File): Boolean = ProcessLock.holder(File(dir, "ui.lock")) != null

        /** Sends [request] to the running UI; false when none answers. */
        fun tell(dir: File, request: String): Boolean = try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use {
                it.connect(UnixDomainSocketAddress.of(File(dir, "window.sock").toPath()))
                it.write(ByteBuffer.wrap("$request\n".toByteArray()))
            }
            true
        } catch (e: IOException) {
            false
        }

        /** Asks the running UI to show its window; false when none answers. */
        fun askToShow(dir: File): Boolean = tell(dir, SHOW)

        /** Asks the running UI to open [url] in the browser; false when none answers (or it isn't a web address). */
        fun askToOpen(dir: File, url: String): Boolean =
            isWebAddress(url) && url.length < MAX_REQUEST - OPEN.length - 1 && url.none { it == '\n' || it == '\r' } && tell(dir, OPEN + url)

        internal fun isWebAddress(url: String) = url.startsWith("http://", true) || url.startsWith("https://", true)
    }
}
