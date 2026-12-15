package dev.tandem.desktop.service

import dev.tandem.app.fs.Fs
import dev.tandem.app.modules.Detected
import dev.tandem.app.modules.DeviceSettings
import dev.tandem.app.modules.EmulatorModule
import java.io.File
import java.io.IOException

/**
 * Ties what this PC knows of an emulator's items (state.json) to the data folder it learnt them from. The per-item
 * state holds no folder, so after a switch (Settings › Change folder, or a Flatpak install that now wins over XDG)
 * the first scan of the new folder would upload against the old folder's base and fast-forward over the server's
 * head. [guard] wraps the module: the folder its detection last found is kept in [file]; when detection finds another
 * one, [forget] queues the emulator to be forgotten (as Android's variant switch does), the new folder is recorded,
 * [restart] ends the session, and this detection fails (an IOException: the scan skips the emulator, a delivery stays
 * un-acked). The next session forgets first and syncs the new folder as a first sync under the server's review.
 * While the forget is queued ([pending]) every detection fails, so a second delivery in the ending session can't
 * slip through once the new folder is recorded. A PC that never recorded a folder (first run, an older version)
 * records the one it finds.
 */
internal class DataRootPin(
    private val file: File,
    private val forget: () -> Unit,
    private val restart: () -> Unit,
    /** True while this emulator's forget is queued, not yet applied by a session start. */
    private val pending: () -> Boolean,
    private val log: (String) -> Unit,
) {
    private val lock = Any()
    /** Bumped by [reset]: a guard made before it (the ending session's) neither records nor restarts. */
    @Volatile private var generation = 0

    val pinned: String? get() = synchronized(lock) { runCatching { file.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() } }

    /** After the caller queued the forget itself (a folder the user chose): the next detection records without a restart. */
    fun reset() = synchronized(lock) { generation++; file.delete(); Unit }

    fun guard(m: EmulatorModule): EmulatorModule {
        val gen = generation
        return object : EmulatorModule by m {
            override fun detect(fs: Fs, settings: DeviceSettings): Detected? = m.detect(fs, settings)?.also { check(gen, m.emulatorId, it.dataRoot) }
        }
    }

    private fun check(gen: Int, id: String, root: String) = synchronized(lock) {
        // Until a session start applies the queued forget, the state still describes the old folder: every detection
        // in the ending session refuses (a second delivery in the same pass, a guard made before a reset), not only
        // the one that saw the switch, so nothing reaches an upload or a write against the old base.
        if (pending()) throw IOException("$id's data folder changed: waiting for the session to restart")
        if (gen != generation) return
        val was = pinned
        if (was == root) return
        if (was != null) {
            forget()   // before the new folder is recorded: a crash in between forgets again, never not at all
            log("$id: data folder changed from $was to $root; forgetting what this PC knew and restarting")
        }
        writeAtomic(file, "$root\n".toByteArray(), private = false)
        if (was != null) {
            restart()
            throw IOException("$id's data folder changed: restarting the session")
        }
    }
}
