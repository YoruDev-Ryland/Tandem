package dev.tandem.desktop.fs

import dev.tandem.app.fs.FileEntry
import dev.tandem.app.fs.Fs
import dev.tandem.app.fs.FsUnavailableException
import dev.tandem.app.shell.ShellFsCore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/** The desktop [Fs]: plain files through [ShellFsCore], and a /proc based process check that fails closed. */
class LinuxFs(private val procRoot: File = File("/proc")) : Fs {
    override fun list(dir: String): List<FileEntry> = ShellFsCore.list(dir)
    override fun walk(dir: String): List<FileEntry> = ShellFsCore.walk(dir)
    override fun stat(path: String): FileEntry? = ShellFsCore.stat(path)
    override fun exists(path: String): Boolean = ShellFsCore.exists(path)
    override fun openRead(path: String): InputStream = File(path).inputStream()
    override fun writeAtomic(path: String, data: InputStream) = ShellFsCore.writeAtomic(path, data)
    override fun delete(path: String): Boolean = ShellFsCore.delete(path)
    override fun copy(src: String, dst: String) = ShellFsCore.copy(src, dst)

    override fun installedPackages(): Set<String> = setOf("eden")

    /**
     * True when a process named exactly one of [pkgs] runs: its `comm` (the kernel truncates it to 15 chars) or the
     * basename of its `exe` target (an AppImage's `comm` can differ from the binary under /tmp/.mount_*).
     * Throws [FsUnavailableException] when [procRoot] can't be listed or a live process can't be read; a process
     * that vanishes mid-scan is skipped.
     */
    override fun isAnyProcessAlive(pkgs: Collection<String>): Boolean {
        val wanted = pkgs.toSet()
        if (wanted.isEmpty()) return false
        val wantedComm = wanted.map { it.take(COMM_MAX) }.toSet()
        val dirs = try { procRoot.listFiles() } catch (e: SecurityException) { null }
            ?: throw FsUnavailableException("cannot list $procRoot")
        for (d in dirs) {
            if (d.name.isEmpty() || !d.name.all { it in '0'..'9' }) continue
            val comm = try {
                File(d, "comm").readText().trimEnd('\n')
            } catch (e: IOException) {
                if (e is java.io.FileNotFoundException && !d.exists()) continue
                if (!d.exists()) continue
                // exists but has no readable comm: a vanishing process or a hidden one; only a missing file is a race
                if (e is java.io.FileNotFoundException) null
                else throw FsUnavailableException("cannot read ${d.path}/comm: ${e.message}")
            } catch (e: SecurityException) {
                throw FsUnavailableException("cannot read ${d.path}/comm: ${e.message}")
            }
            if (comm != null && comm in wantedComm) return true
            val exe = try {
                Files.readSymbolicLink(File(d, "exe").toPath()).fileName?.toString()?.removeSuffix(" (deleted)")
            } catch (_: NoSuchFileException) { null }
            catch (_: IOException) { null }          // kernel threads / other users' processes: no exe to read
            catch (_: UnsupportedOperationException) { null }
            catch (_: SecurityException) { null }
            if (exe != null && exe in wanted) return true
        }
        return false
    }

    private companion object { const val COMM_MAX = 15 }
}
