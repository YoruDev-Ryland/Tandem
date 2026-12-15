package dev.tandem.app.modules.eden

import dev.tandem.app.fs.LocalFs
import dev.tandem.app.model.ItemKind
import dev.tandem.app.modules.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Fixture trees shaped like the owner's PC (an AppImage Eden using the XDG folders), built in a temp dir. */
class EdenLinuxLayoutTest {
    @get:Rule val tmp = TemporaryFolder()
    private val none = DeviceSettings(emptyList(), emptyMap())
    private val profile = "0A71A7EBB08686350E7C09F363F65DFE"

    private val home by lazy { tmp.newFolder("home").path }
    private val dataHome by lazy { "$home/.local/share" }
    private val configHome by lazy { "$home/.config" }
    private val xdgData by lazy { "$dataHome/eden" }

    /** LocalFs with no installed packages: Linux detection goes by folders. */
    private val fs = LocalFs()

    private fun module(override: String? = null) = EdenModule(EdenLayout.Linux(home, dataHome, configHome, override))

    private fun mkdirs(path: String) = File(path).also { it.mkdirs() }.path
    private fun put(path: String, bytes: ByteArray = byteArrayOf(1, 2, 3)) {
        val f = File(path); f.parentFile.mkdirs(); f.writeBytes(bytes)
    }

    /** An Eden data root as on the owner's PC: nand with the one profile, the avatar file, keys. */
    private fun dataRoot(root: String) {
        mkdirs("$root/nand/user/save/0000000000000000/$profile")
        put("$root/nand/system/save/8000000000000010/su/avators/profiles.dat")
        mkdirs("$root/keys")
    }

    private fun qtConfig(path: String, nand: String? = null, save: String? = null, gamedirs: List<String> = emptyList()) {
        val ui = buildString {
            append("Paths\\gamedirs\\size=${gamedirs.size}\n")
            gamedirs.forEachIndexed { i, p ->
                val n = i + 1
                append("Paths\\gamedirs\\$n\\deep_scan\\default=true\nPaths\\gamedirs\\$n\\deep_scan=false\n")
                append("Paths\\gamedirs\\$n\\expanded\\default=true\nPaths\\gamedirs\\$n\\expanded=true\n")
                append("Paths\\gamedirs\\$n\\path\\default=false\nPaths\\gamedirs\\$n\\path=$p\n")
            }
        }
        put(path, """
            |[Data%20Storage]
            |dump_directory\default=true
            |dump_directory=
            |nand_directory\default=${nand == null}
            |nand_directory=${nand ?: ""}
            |save_directory\default=${save == null}
            |save_directory=${save ?: ""}
            |
            |[UI]
            |$ui
        """.trimMargin().toByteArray())
    }

    private fun xdgConfig(nand: String? = null, save: String? = null, gamedirs: List<String> = emptyList()) =
        qtConfig("$configHome/eden/qt-config.ini", nand, save, gamedirs)

    @Test fun xdg_install_is_detected_with_nand_from_qt_config() {
        dataRoot(xdgData)
        val nand = mkdirs("$home/Switch/nand")
        xdgConfig(nand = nand)
        val d = module().detect(fs, none)!!
        assertEquals("eden", d.emulatorId)
        assertEquals("xdg", d.extraRoots["install"])
        assertEquals("", d.version)
        assertEquals(xdgData, d.dataRoot)
        assertEquals(nand, d.extraRoots["nand"])
        assertEquals("$nand/user/save", d.extraRoots["saveRoot"])
    }

    @Test fun owners_layout_finds_the_profile_and_targets_it() {
        dataRoot(xdgData)
        xdgConfig(nand = "$xdgData/nand")
        val m = module()
        val d = m.detect(fs, none)!!
        assertEquals("$xdgData/nand/user/save", d.extraRoots["saveRoot"])
        assertEquals(emptyList<LocalItem>(), m.saveItems(fs, d))
        assertEquals("$xdgData/nand/user/save/0000000000000000/$profile/0100AAAA00000000",
            m.targetDirFor(fs, d, ItemKind.Save, "0100AAAA00000000", "", ""))
    }

    @Test fun detect_is_null_without_any_install() {
        xdgConfig()
        mkdirs(xdgData)   // a data folder without nand is not an install
        assertNull(module().detect(fs, none))
    }

    @Test fun flatpak_install_is_detected() {
        dataRoot(xdgData)
        xdgConfig()
        mkdirs("$home/.var/app/org.other.App/data/eden/nand")
        mkdirs("$home/.var/app/dev.eden_emu.EdenEmpty/data/eden")   // no nand: skipped
        val app = "$home/.var/app/dev.eden_emu.Eden"
        dataRoot("$app/data/eden")
        val save = mkdirs("$home/flat-saves")
        qtConfig("$app/config/eden/qt-config.ini", save = save)
        val d = module().detect(fs, none)!!
        assertEquals("flatpak:dev.eden_emu.Eden", d.extraRoots["install"])
        assertEquals("$app/data/eden", d.dataRoot)
        assertEquals("$app/data/eden/nand", d.extraRoots["nand"])
        assertEquals("$save/user/save", d.extraRoots["saveRoot"])
    }

    @Test fun override_wins() {
        dataRoot(xdgData)
        dataRoot("$home/.var/app/dev.eden_emu.Eden/data/eden")
        xdgConfig()
        val over = mkdirs("$home/Portable/user")
        val d = module(over).detect(fs, none)!!
        assertEquals("override", d.extraRoots["install"])
        assertEquals(over, d.dataRoot)
        assertEquals("$over/nand", d.extraRoots["nand"])
        assertEquals("$over/nand/user/save", d.extraRoots["saveRoot"])
    }

    @Test fun override_ignores_the_xdg_configs_nand_directory() {
        dataRoot(xdgData)
        val games = mkdirs("$home/Games/Switch")
        xdgConfig(nand = "$xdgData/nand", save = mkdirs("$home/xdg-saves"), gamedirs = listOf(games))
        val over = mkdirs("$home/Portable/user")
        dataRoot(over)
        put("$games/Zelda [0100BBBB00000000].xci")
        val m = module(over)
        val d = m.detect(fs, none)!!
        assertEquals(over, d.dataRoot)
        assertEquals("$over/nand", d.extraRoots["nand"])
        assertEquals("$over/nand/user/save", d.extraRoots["saveRoot"])
        assertEquals("gamedirs still come from the xdg config", listOf("0100BBBB00000000"),
            m.installedGames(fs, d, none).map { it.gameKey })
    }

    @Test fun linux_detected_package_is_eden_for_every_install_kind() {
        dataRoot(xdgData)
        xdgConfig()
        val m = module()
        assertEquals("eden", m.detect(fs, none)!!.pkg)
        dataRoot("$home/.var/app/dev.eden_emu.Eden/data/eden")
        assertEquals("flatpak:dev.eden_emu.Eden", m.detect(fs, none)!!.extraRoots["install"])
        assertEquals("eden", m.detect(fs, none)!!.pkg)
        val over = mkdirs("$home/Portable/user")
        val o = module(over).detect(fs, none)!!
        assertEquals("override", o.extraRoots["install"])
        assertEquals("eden", o.pkg)
        assertEquals(listOf("eden"), module().processPackages(o))
    }

    @Test fun missing_override_falls_back_to_detection() {
        dataRoot(xdgData)
        xdgConfig()
        assertEquals("xdg", module("$home/nowhere").detect(fs, none)!!.extraRoots["install"])
    }

    @Test fun save_directory_set_moves_the_save_root() {
        dataRoot(xdgData)
        val save = mkdirs("$home/Games/switch-saves")
        xdgConfig(nand = "$xdgData/nand", save = save)
        val d = module().detect(fs, none)!!
        assertEquals("$save/user/save", d.extraRoots["saveRoot"])
        assertEquals("$xdgData/nand", d.extraRoots["nand"])
    }

    @Test fun empty_save_directory_falls_back_to_nand() {
        dataRoot(xdgData)
        xdgConfig()
        val d = module().detect(fs, none)!!
        assertEquals("$xdgData/nand", d.extraRoots["nand"])
        assertEquals("$xdgData/nand/user/save", d.extraRoots["saveRoot"])
    }

    @Test fun usernand_gamedir_scans_registered_contents() {
        dataRoot(xdgData)
        val games = mkdirs("$home/Games/Switch")
        xdgConfig(gamedirs = listOf("SDMC", "UserNAND", "SysNAND", games, "$home/Games/Gone"))
        put("$xdgData/nand/user/Contents/registered/Installed [0100AAAA00000000].nsp")
        put("$xdgData/nand/system/Contents/registered/System [0100CCCC00000000].nsp")
        put("$xdgData/sdmc/Homebrew [0100DDDD00000000].nsp")
        put("$games/Zelda [0100BBBB00000000].xci")
        put("$xdgData/nand/user/save/0000000000000000/$profile/0100EEEE00000000/save.bin")
        val m = module()
        val d = m.detect(fs, none)!!
        val got = m.installedGames(fs, d, none)
        assertEquals(listOf("0100AAAA00000000", "0100BBBB00000000", "0100EEEE00000000"), got.map { it.gameKey })
        assertEquals("Installed", got[0].displayName)
        assertEquals("Zelda", got[1].displayName)
    }

    @Test fun config_bundle_is_empty_on_linux() {
        dataRoot(xdgData)
        xdgConfig()
        put("$xdgData/config/config.ini")
        val m = module()
        val d = m.detect(fs, none)!!
        assertEquals(emptyMap<String, String>(), m.configBundle(fs, d).files)
        assertNull(m.vaultTarget(fs, d, "keys", "prod.keys"))
        assertNull(m.vaultTarget(fs, d, "firmware", "fw"))
    }

    @Test fun linux_package_is_eden() {
        assertEquals(listOf("eden"), module().packages)
        assertEquals("eden", module().emulatorId)
    }

    @Test fun android_layout_unchanged() {
        assertEquals(listOf("dev.eden.eden_emulator", "dev.eden.eden_emulator.combo", "dev.igawa6.edenduo"), EdenModule().packages)
        val f = LocalFs().apply { packages.add("dev.eden.eden_emulator") }
        val d = EdenModule(EdenLayout.Android()).detect(f, none)!!
        assertEquals("/storage/emulated/0/Android/data/dev.eden.eden_emulator/files", d.dataRoot)
        assertEquals(d, EdenModule().detect(f, none))
        assertEquals(d.dataRoot, EdenModule("/storage/emulated/0").detect(f, none)!!.dataRoot)
    }
}
