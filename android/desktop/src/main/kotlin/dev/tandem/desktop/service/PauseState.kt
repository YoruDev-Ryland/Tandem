package dev.tandem.desktop.service

import java.io.File
import kotlinx.serialization.Serializable

/**
 * "Pause syncing": the expiry, kept in [file] so a restart stays paused. An expired or unreadable file counts as not
 * paused. [clock] is wall-clock ms.
 */
class PauseState(private val file: File, private val clock: () -> Long) {
    @Serializable private data class Data(val untilMillis: Long)

    @Volatile private var until: Long? = readJson(file, Data.serializer())?.untilMillis

    /** When the pause ends, or null when not paused. */
    val untilMillis: Long? get() = until?.takeIf { it > clock() }

    fun isPaused(): Boolean = untilMillis != null

    @Synchronized
    fun pause(millis: Long) {
        val u = clock() + millis
        writeJsonAtomic(file, Data.serializer(), Data(u))
        until = u
    }

    @Synchronized
    fun resume() {
        until = null
        file.delete()
    }
}
