package dev.tandem.desktop.ipc

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel

internal const val MAX_LINE_BYTES = 1 shl 20

internal class LineTooLongException : java.io.IOException("line too long")

/** Reads `\n`-terminated UTF-8 lines from a blocking channel, refusing any longer than [max] bytes. */
internal class LineReader(private val ch: ReadableByteChannel, private val max: Int = MAX_LINE_BYTES) {
    private val buf = ByteBuffer.allocate(8192).also { it.limit(0) }
    private val line = ByteArrayOutputStream()

    /** The next line, or null at end of stream (a last line without its `\n` is dropped). */
    fun readLine(): String? {
        while (true) {
            while (buf.hasRemaining()) {
                val b = buf.get()
                if (b == '\n'.code.toByte()) return line.toString(Charsets.UTF_8).also { line.reset() }
                line.write(b.toInt())
                if (line.size() > max) throw LineTooLongException()
            }
            buf.clear()
            val n = ch.read(buf)
            buf.flip()
            if (n < 0) return null
        }
    }
}

internal fun WritableByteChannel.writeFully(text: String) {
    val b = ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
    while (b.hasRemaining()) write(b)
}
