package dev.tandem.desktop.service

import dev.tandem.app.fs.Fs
import dev.tandem.app.modules.ConfigBundleFiles
import dev.tandem.app.modules.Detected
import dev.tandem.app.modules.DeviceSettings
import dev.tandem.app.modules.EmulatorModule
import dev.tandem.app.model.InstalledGame
import dev.tandem.app.model.ItemKind
import dev.tandem.app.modules.LocalItem
import dev.tandem.desktop.fs.LinuxFs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DataRootPinTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakeEden(@Volatile var root: String) : EmulatorModule {
        override val emulatorId = "eden"
        override val packages = listOf("eden")
        override fun detect(fs: Fs, settings: DeviceSettings) = Detected("eden", "eden", "1", root)
        override fun saveItems(fs: Fs, d: Detected) = emptyList<LocalItem>()
        override fun watchDirs(fs: Fs, d: Detected) = emptyList<String>()
        override fun installedGames(fs: Fs, d: Detected, settings: DeviceSettings) = emptyList<InstalledGame>()
        override fun configBundle(fs: Fs, d: Detected) = ConfigBundleFiles(emptyMap())
        override fun targetDirFor(fs: Fs, d: Detected, kind: ItemKind, gameKey: String, slot: String, core: String) = root
    }

    private val fs = LinuxFs()
    private val settings = DeviceSettings(emptyList(), emptyMap())

    @Test fun `every detection in the ending session refuses after a switch, not only the first`() {
        val queued = mutableSetOf<String>()
        var restarts = 0
        val pin = DataRootPin(File(tmp.root, "eden-root"), forget = { queued += "eden" }, restart = { restarts++ },
            pending = { "eden" in queued }, log = {})
        val eden = FakeEden("/old")
        val guarded = pin.guard(eden)
        assertNotNull(guarded.detect(fs, settings))           // records /old
        eden.root = "/new"
        assertThrows(IOException::class.java) { guarded.detect(fs, settings) }   // the switch
        // A second delivery in the same pass, before the session is cancelled: /new is already recorded.
        assertThrows(IOException::class.java) { guarded.detect(fs, settings) }
        assertEquals(1, restarts)
        // The next session applies the forget first; then the new folder syncs.
        queued.clear()
        assertNotNull(pin.guard(eden).detect(fs, settings))
    }

    @Test fun `a folder the user chose refuses in the ending session until the forget is applied`() {
        val queued = mutableSetOf<String>()
        val pin = DataRootPin(File(tmp.root, "eden-root"), forget = { queued += "eden" }, restart = {},
            pending = { "eden" in queued }, log = {})
        val eden = FakeEden("/old")
        val old = pin.guard(eden)
        assertNotNull(old.detect(fs, settings))
        queued += "eden"; pin.reset()                          // Settings › Change folder
        assertThrows(IOException::class.java) { old.detect(fs, settings) }
        queued.clear()
        assertNotNull(pin.guard(eden).detect(fs, settings))
    }
}
