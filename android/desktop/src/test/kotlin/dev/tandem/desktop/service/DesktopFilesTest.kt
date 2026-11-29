package dev.tandem.desktop.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `the key file's bytes reach the disk before the rename`() {
        val f = File(tmp.root, "device.key").apply { writeText("old-key") }
        val synced = mutableListOf<String>()
        KeyFile(f, fsync = { ch ->
            // Synced while the temp file holds the new key and the real file still the old one.
            ch.position(0)
            val buf = java.nio.ByteBuffer.allocate(64)
            ch.read(buf)
            synced += String(buf.array(), 0, buf.position())
            assertEquals("old-key", f.readText())
        }).write("new-key")
        assertEquals(listOf("new-key"), synced)
        assertEquals("new-key", f.readText())
        assertFalse(File(tmp.root, "device.key.tmp").exists())
    }
}
