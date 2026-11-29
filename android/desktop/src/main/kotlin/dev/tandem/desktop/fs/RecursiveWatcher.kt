package dev.tandem.desktop.fs

import dev.tandem.app.shell.WatchTree
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchKey
import java.nio.file.WatchService

/**
 * Watches directory trees. [onChanged] gets the directory whose contents changed, from the poll thread, so it must be
 * cheap. New subdirectories are registered as they appear (a new save folder needs no restart); at most 4000 are watched.
 */
class RecursiveWatcher(private val onChanged: (dir: String) -> Unit) : AutoCloseable {
    private val lock = Any()
    private val tree = WatchTree(4000)
    private val keys = HashMap<WatchKey, Path>()
    private var service: WatchService? = null
    private var thread: Thread? = null
    private var closed = false

    fun watch(dirs: List<String>) {
        synchronized(lock) {
            check(!closed) { "closed" }
            val ws = service ?: FileSystems.getDefault().newWatchService().also {
                service = it
                thread = Thread({ loop(it) }, "tandem-watcher").apply { isDaemon = true; start() }
            }
            dirs.forEach { registerTree(ws, Path.of(it)) }
        }
    }

    fun unwatchAll() {
        synchronized(lock) {
            keys.keys.forEach { it.cancel() }
            keys.clear()
            tree.clear()
        }
    }

    override fun close() {
        val t: Thread?
        synchronized(lock) {
            if (closed) return
            closed = true
            unwatchAllLocked()
            runCatching { service?.close() }
            service = null
            t = thread
            thread = null
        }
        if (t != null && t !== Thread.currentThread()) t.join(2000)
    }

    private fun unwatchAllLocked() { keys.keys.forEach { it.cancel() }; keys.clear(); tree.clear() }

    private fun registerTree(ws: WatchService, root: Path) {
        if (!Files.isDirectory(root)) return
        try {
            Files.walkFileTree(root, object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
                    if (register(ws, dir)) java.nio.file.FileVisitResult.CONTINUE else java.nio.file.FileVisitResult.SKIP_SUBTREE
                override fun visitFileFailed(file: Path, exc: IOException) = java.nio.file.FileVisitResult.CONTINUE
            })
        } catch (_: IOException) { }
    }

    private fun register(ws: WatchService, dir: Path): Boolean {
        val p = dir.toString()
        if (tree.contains(p)) return true
        if (!tree.add(p)) return false
        return try {
            keys[dir.register(ws, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)] = dir
            true
        } catch (_: IOException) { tree.removeSubtree(p); true }   // gone already: keep walking siblings
    }

    private fun rescanAfterOverflow(ws: WatchService, key: WatchKey, dir: Path) {
        synchronized(lock) {
            if (!closed && service === ws && keys.containsKey(key)) registerTree(ws, dir)
        }
    }

    /** Test hook: the overflow rescan of [dir]'s subtree. */
    internal fun rescanForTest(dir: String) {
        synchronized(lock) {
            val ws = service ?: return
            if (!closed) registerTree(ws, Path.of(dir))
        }
    }

    private fun loop(ws: WatchService) {
        while (true) {
            val key = try { ws.take() } catch (_: ClosedWatchServiceException) { return } catch (_: InterruptedException) { return }
            val dir = synchronized(lock) { keys[key] }
            if (dir != null) {
                var overflow = false
                for (ev in key.pollEvents()) {
                    if (ev.kind() == OVERFLOW) { overflow = true; continue }
                    if (ev.kind() == ENTRY_CREATE) {
                        val child = dir.resolve(ev.context() as Path)
                        synchronized(lock) {
                            if (!closed && service === ws && keys.containsKey(key)) registerTree(ws, child)
                        }
                    }
                }
                // Lost events may have hidden new subfolders: register whatever is unregistered below this dir.
                if (overflow) rescanAfterOverflow(ws, key, dir)
                runCatching { onChanged(dir.toString()) }
            }
            if (!key.reset()) synchronized(lock) {
                keys.remove(key)?.let { tree.removeSubtree(it.toString()) }
            }
        }
    }
}
