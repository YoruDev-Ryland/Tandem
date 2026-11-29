package dev.tandem.desktop.fs

import dev.tandem.app.fs.FsUnavailableException
import dev.tandem.app.shell.ShellFsCore
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxFsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun proc(pid: String, comm: String? = null, exe: String? = null): File {
        val root = File(tmp.root, "proc").also { it.mkdirs() }
        val d = File(root, pid).also { it.mkdirs() }
        comm?.let { File(d, "comm").writeText("$it\n") }
        exe?.let { Files.createSymbolicLink(File(d, "exe").toPath(), File(it).toPath()) }
        return root
    }

    @Test fun `process check finds eden by comm`() {
        val root = proc("123", comm = "eden")
        assertTrue(LinuxFs(root).isAnyProcessAlive(listOf("eden")))
        assertFalse(LinuxFs(root).isAnyProcessAlive(listOf("yuzu")))
    }

    @Test fun `process check finds an AppImage eden by exe`() {
        val root = proc("77", comm = "AppRun", exe = "/tmp/.mount_Eden-abc/bin/eden")
        assertTrue(LinuxFs(root).isAnyProcessAlive(listOf("eden")))
        val other = tmp.newFolder("other")
        File(other, "78").mkdirs()
        File(other, "78/comm").writeText("edenx\n")
        Files.createSymbolicLink(File(other, "78/exe").toPath(), File("/usr/bin/edenx").toPath())
        assertFalse(LinuxFs(other).isAnyProcessAlive(listOf("eden")))
    }

    @Test fun `comm truncated to 15 chars still matches`() {
        val root = proc("5", comm = "a-very-long-nam")
        assertTrue(LinuxFs(root).isAnyProcessAlive(listOf("a-very-long-name")))
    }

    @Test fun `a vanished process is skipped`() {
        val root = proc("9")   // no comm, no exe
        assertFalse(LinuxFs(root).isAnyProcessAlive(listOf("eden")))
    }

    @Test fun `process check fails closed when proc is unreadable`() {
        assertThrows(FsUnavailableException::class.java) {
            LinuxFs(File(tmp.root, "missing")).isAnyProcessAlive(listOf("eden"))
        }
    }

    @Test fun `installedPackages is eden`() = assertEquals(setOf("eden"), LinuxFs().installedPackages())

    @Test fun `writeAtomic leaves no temp file`() {
        val fs = LinuxFs(File(tmp.root, "proc"))
        val target = File(tmp.root, "a/b/save.bin")
        fs.writeAtomic(target.path, "hello".byteInputStream())
        assertEquals("hello", target.readText())
        assertTrue(target.parentFile.list()!!.none { ShellFsCore.isTmp(it) })
        assertEquals(listOf("save.bin"), fs.list(target.parent).map { File(it.path).name })
        assertTrue(fs.delete(target.path))
        assertFalse(fs.exists(target.path))
    }
}
