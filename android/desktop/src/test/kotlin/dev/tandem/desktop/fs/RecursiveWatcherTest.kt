package dev.tandem.desktop.fs

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecursiveWatcherTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun await(ms: Long = 2000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    @Test fun `new subfolder is watched`() {
        val seen = CopyOnWriteArrayList<String>()
        RecursiveWatcher { seen += it }.use { w ->
            w.watch(listOf(tmp.root.path))
            val b = File(tmp.root, "A/B").also { it.mkdirs() }
            // the watcher must pick up A and B; write once they are registered
            Thread.sleep(300)
            File(b, "file").writeText("x")
            assertTrue(seen.toString(), await { b.path in seen })
        }
    }

    @Test fun `existing subfolders are watched`() {
        val sub = File(tmp.root, "p/T").also { it.mkdirs() }
        val seen = CopyOnWriteArrayList<String>()
        RecursiveWatcher { seen += it }.use { w ->
            w.watch(listOf(tmp.root.path))
            File(sub, "f").writeText("x")
            assertTrue(await { sub.path in seen })
        }
    }

    @Test fun `unwatchAll stops callbacks`() {
        val seen = CopyOnWriteArrayList<String>()
        RecursiveWatcher { seen += it }.use { w ->
            w.watch(listOf(tmp.root.path))
            w.unwatchAll()
            File(tmp.root, "f").writeText("x")
            Thread.sleep(500)
            assertTrue(seen.toString(), seen.isEmpty())
        }
    }

    @Test fun `rescan after an overflow registers folders whose create events were lost`() {
        val seen = CopyOnWriteArrayList<String>()
        RecursiveWatcher { seen += it }.use { w ->
            w.watch(listOf(tmp.root.path))
            w.unwatchAll()                       // as if the ENTRY_CREATE events were never delivered
            val sub = File(tmp.root, "N/T").also { it.mkdirs() }
            w.rescanForTest(tmp.root.path)
            File(sub, "f").writeText("x")
            assertTrue(seen.toString(), await { sub.path in seen })
        }
    }
}
