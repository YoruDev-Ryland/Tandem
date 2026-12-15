package dev.tandem.desktop.install

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * The window process's log file (state/ui.log). Started from the app menu or at login its stderr goes nowhere, so
 * this is the only record of a tray or window that didn't come up. Each UI start begins it fresh; writing stops at
 * [capBytes]. A file that can't be written is ignored.
 */
class UiLog private constructor(private val out: OutputStream?, private val capBytes: Long) : Closeable {
    private var written = 0L
    private val time = DateTimeFormatter.ofPattern("HH:mm:ss")

    @Synchronized
    fun line(s: String) {
        val o = out ?: return
        val bytes = "${LocalTime.now().format(time)} $s\n".toByteArray()
        if (written + bytes.size > capBytes) return
        try { o.write(bytes); o.flush(); written += bytes.size } catch (_: IOException) {}
    }

    @Synchronized
    override fun close() { runCatching { out?.close() } }

    companion object {
        fun open(file: File, capBytes: Long = 1_000_000): UiLog = UiLog(
            runCatching { file.parentFile?.mkdirs(); file.outputStream() }.getOrNull(), capBytes)
    }
}
