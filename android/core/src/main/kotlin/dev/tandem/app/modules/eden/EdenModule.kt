package dev.tandem.app.modules.eden

import dev.tandem.app.fs.FsUnavailableException
import dev.tandem.app.fs.Fs
import dev.tandem.app.model.InstalledGame
import dev.tandem.app.model.ItemKind
import dev.tandem.app.modules.*

/**
 * Eden (yuzu family). [layout] picks the platform's folders: Android's app data (the default), or Linux's install
 * kinds (see [EdenLayout.Linux]). Saves, profiles and title ids work the same on both.
 */
class EdenModule(layout: EdenLayout = EdenLayout.Android()) : EmulatorModule {
    /** [internalRoot] replaces /storage/emulated/0 (for tests). */
    constructor(internalRoot: String) : this(EdenLayout.Android(internalRoot))

    private val internalRoot = (layout as? EdenLayout.Android)?.internalRoot ?: "/storage/emulated/0"
    private val linux = layout as? EdenLayout.Linux

    private fun rooted(p: String): String {
        if (linux != null) return p
        val c = Paths.canonical(p)
        return if (internalRoot != "/storage/emulated/0" && c.startsWith("/storage/emulated/0")) internalRoot + c.removePrefix("/storage/emulated/0") else c
    }

    override val emulatorId = "eden"

    override val displayName = "Eden"
    override val packages =
        if (linux != null) listOf(LINUX_PACKAGE) else listOf("dev.eden.eden_emulator", "dev.eden.eden_emulator.combo", "dev.igawa6.edenduo")

    private val hex16 = Regex("[0-9A-Fa-f]{16}")
    private val hex32 = Regex("[0-9A-Fa-f]{32}")
    private val titleInName = Regex("\\[(0100[0-9A-Fa-f]{12})\\]")
    private val userId = "0000000000000000"

    override fun detect(fs: Fs, settings: DeviceSettings): Detected? {
        if (linux != null) return detectLinux(fs, linux)
        val pkg = activePackage(fs.installedPackages(), settings) ?: return null
        val root = rooted("/sdcard/Android/data/$pkg/files")
        val cfg = readConfig(fs, root)
        return Detected(emulatorId, pkg, "", root, mapOf("saveRoot" to saveRoot(cfg, root), "nand" to nand(cfg, root), "INTERNAL" to internalRoot))
    }

    /**
     * Linux: the override when its folder exists, else the first Flatpak (any app id containing "eden") or XDG data
     * folder that has a nand (its own `nand`, or the one its qt-config.ini names). [Detected.pkg] is always "eden"
     * (the process the running check looks for); the install kind is `extraRoots["install"]`.
     */
    private fun detectLinux(fs: Fs, l: EdenLayout.Linux): Detected? {
        fun found(kind: String, root: String, cfg: Map<String, String>) = Detected(emulatorId, LINUX_PACKAGE, "", root,
            mapOf("saveRoot" to saveRoot(cfg, root), "nand" to nand(cfg, root), INSTALL to kind))
        // The override is Eden's data folder: its own nand. The XDG config's nand/save paths describe the XDG install.
        l.override?.takeIf { fs.stat(it)?.isDir == true }?.let { return found(OVERRIDE, it, emptyMap()) }
        val candidates = fs.list("${l.home}/.var/app")
            .filter { it.isDir && it.path.substringAfterLast('/').contains("eden", ignoreCase = true) }
            .sortedBy { it.path }
            .map { "$FLATPAK${it.path.substringAfterLast('/')}" to "${it.path}/data/eden" } +
            (XDG to "${l.dataHome}/eden")
        for ((kind, root) in candidates) {
            val cfg = readIni(fs, linuxConfigFile(l, kind))
            if (fs.stat("$root/nand")?.isDir == true || fs.stat(nand(cfg, root))?.isDir == true) return found(kind, root, cfg)
        }
        return null
    }

    /** qt-config.ini for a Linux install kind: the Flatpak's own config folder, else XDG's (also for the override). */
    private fun linuxConfigFile(l: EdenLayout.Linux, kind: String): String =
        if (kind.startsWith(FLATPAK)) "${l.home}/.var/app/${kind.removePrefix(FLATPAK)}/config/eden/qt-config.ini"
        else "${l.configHome}/eden/qt-config.ini"

    /** The parsed config for [d]: config/config.ini in the data root on Android, qt-config.ini on Linux. */
    private fun configOf(fs: Fs, d: Detected): Map<String, String> =
        if (linux != null) readIni(fs, linuxConfigFile(linux, d.extraRoots[INSTALL] ?: XDG)) else readConfig(fs, d.dataRoot)

    /** Parsed Qt ini: plain keys, the first non-empty value wins, flattened; keeps "Paths\x" and bare "x" forms. */
    internal fun readConfig(fs: Fs, dataRoot: String): Map<String, String> = readIni(fs, "$dataRoot/config/config.ini")

    private fun readIni(fs: Fs, p: String): Map<String, String> {
        if (!fs.exists(p)) return emptyMap()
        val out = LinkedHashMap<String, String>()
        fs.openRead(p).bufferedReader().useLines { lines ->
            for (l in lines) {
                val i = l.indexOf('=')
                if (i <= 0 || l.startsWith("[") || l.startsWith(";")) continue
                val k = l.substring(0, i)
                if (k.endsWith("\\default")) continue
                val v = l.substring(i + 1).trim().removeSurrounding("\"")
                if (out[k].isNullOrEmpty()) out[k] = v
            }
        }
        return out
    }

    private fun cfgPath(cfg: Map<String, String>, key: String): String? =
        (cfg["Paths\\$key"]?.takeIf { it.isNotEmpty() } ?: cfg[key]?.takeIf { it.isNotEmpty() })?.let { rooted(it) }

    internal fun nand(cfg: Map<String, String>, root: String) = cfgPath(cfg, "nand_directory") ?: "$root/nand"
    internal fun saveRoot(cfg: Map<String, String>, root: String) =
        (cfgPath(cfg, "save_directory") ?: nand(cfg, root)) + "/user/save"

    private fun saveRootOf(d: Detected) = d.extraRoots["saveRoot"] ?: (d.dataRoot + "/nand/user/save")
    private fun nandOf(d: Detected) = d.extraRoots["nand"] ?: (d.dataRoot + "/nand")

    private fun profileDirs(fs: Fs, d: Detected): List<String> =
        fs.list("${saveRootOf(d)}/$userId").filter { it.isDir && hex32.matches(it.path.substringAfterLast('/')) }.map { it.path }

    /** Profile dir with the newest file mtime, or null. */
    internal fun activeProfile(fs: Fs, d: Detected): String? =
        profileDirs(fs, d).maxByOrNull { dir ->
            fs.walk(dir).maxOfOrNull { it.mtimeMillis } ?: 0L
        }

    override fun saveItems(fs: Fs, d: Detected): List<LocalItem> {
        val prof = activeProfile(fs, d) ?: return emptyList()
        return fs.list(prof).filter { it.isDir && hex16.matches(it.path.substringAfterLast('/')) }.map {
            val dir = it.path
            val files = fs.walk(dir).map { f -> f.path.removePrefix("$dir/") }.sorted()
            LocalItem(ItemKind.Save, dir.substringAfterLast('/').uppercase(), "", "", dir, files)
        }.sortedBy { it.gameKey }
    }

    override fun watchDirs(fs: Fs, d: Detected): List<String> =
        listOfNotNull(activeProfile(fs, d), saveRootOf(d)).distinct()

    override fun installedGames(fs: Fs, d: Detected, settings: DeviceSettings): List<InstalledGame> {
        val found = LinkedHashMap<String, String?>()
        fun add(id: String, name: String?) {
            val k = normalizeTitleId(id)
            if (found[k] == null) found[k] = name
        }
        val dirs = LinkedHashSet<String>()
        configOf(fs, d).filterKeys { Regex("Paths\\\\gamedirs\\\\\\d+\\\\path").matches(it) }.values
            .mapNotNullTo(dirs) { if (linux != null) linuxGameDir(fs, d, it) else ContentUris.toPath(it, d.extraRoots) }
        settings.romDirs.mapTo(dirs) { Paths.canonical(it) }
        for (dir in dirs) {
            for (f in fs.walk(dir)) {
                val name = f.path.substringAfterLast('/')
                val stem = name.substringBeforeLast('.', name)
                val m = titleInName.find(name)
                if (m != null) {
                    add(m.groupValues[1], stem.replace(titleInName, "").trim().ifEmpty { null })
                } else if (name.endsWith(".nsp", true)) {
                    ticketTitleId(fs, f.path)?.let { add(it, stem) }
                }
            }
        }
        saveItems(fs, d).forEach { add(it.gameKey, null) }
        return found.map { (k, v) -> InstalledGame(k, v) }.sortedBy { it.gameKey }
    }

    /** A Linux gamedir entry as a folder to scan: `UserNAND` is the NAND's registered contents, `SDMC`/`SysNAND` none. */
    private fun linuxGameDir(fs: Fs, d: Detected, entry: String): String? = when (entry) {
        "SDMC", "SysNAND" -> null
        "UserNAND" -> "${nandOf(d)}/user/Contents/registered"
        else -> entry.takeIf { it.startsWith("/") && fs.stat(it)?.isDir == true }
    }

    /** Maps update (low 12 bits 0x800) and DLC (non-zero low bits) title ids to the base application id. */
    internal fun normalizeTitleId(id: String): String {
        val v = id.toULongOrNull(16) ?: return id.uppercase()
        if (v < 0x1000UL) return id
        val low = v and 0xFFFUL
        val base = when {
            low == 0x800UL -> v - 0x800UL
            low != 0UL -> (v and 0xFFFUL.inv()) - 0x1000UL
            else -> v
        }
        return base.toString(16).uppercase().padStart(16, '0')
    }

    /** Reads only the PFS0 header; returns base TitleID from the first .tik entry name. */
    internal fun ticketTitleId(fs: Fs, path: String): String? = try {
        fs.openRead(path).use { ins ->
            val head = ins.readNBytes(16)
            if (head.size < 16 || String(head, 0, 4, Charsets.US_ASCII) != "PFS0") return null
            fun u32(o: Int) = (head[o].toLong() and 0xFF) or ((head[o + 1].toLong() and 0xFF) shl 8) or
                ((head[o + 2].toLong() and 0xFF) shl 16) or ((head[o + 3].toLong() and 0xFF) shl 24)
            val count = u32(4); val strSize = u32(8)
            if (count !in 0..65536 || strSize !in 0..(4L shl 20)) return null
            val rest = ins.readNBytes((count * 0x18 + strSize).toInt())
            if (rest.size < count * 0x18 + strSize) return null
            val strs = rest.copyOfRange((count * 0x18).toInt(), rest.size)
            val names = String(strs, Charsets.ISO_8859_1).split('\u0000')
            val tik = names.firstOrNull { it.endsWith(".tik", true) && it.length >= 16 && hex16.matches(it.take(16)) }
            tik?.take(16)?.let { (it.take(13) + "000").uppercase() }
        }
    } catch (fu: FsUnavailableException) { throw fu } catch (_: Exception) { null }

    /** Nothing on Linux: config sync is Android-only for now. */
    override fun configBundle(fs: Fs, d: Detected): ConfigBundleFiles {
        if (linux != null) return ConfigBundleFiles(emptyMap())
        val cfg = "${d.dataRoot}/config"
        val out = sortedMapOf<String, String>()
        if (fs.exists("$cfg/config.ini")) out["data/config/config.ini"] = "$cfg/config.ini"
        for (sub in listOf("custom", "input")) {
            fs.list("$cfg/$sub").filter { !it.isDir && it.path.endsWith(".ini") }.forEach {
                out["data/config/$sub/${it.path.substringAfterLast('/')}"] = it.path
            }
        }
        return ConfigBundleFiles(out)
    }

    override fun targetDirFor(fs: Fs, d: Detected, kind: ItemKind, gameKey: String, slot: String, core: String): String {
        if (!hex16.matches(gameKey)) throw ModuleException("invalid Eden title id: '$gameKey'")
        Paths.requireSafeSegment(gameKey)
        val base = "${saveRootOf(d)}/$userId"
        val profile = activeProfile(fs, d)?.substringAfterLast('/') ?: avatarProfile(fs, d)
            ?: throw ModuleException("no Eden profile yet; open Eden once")
        Paths.requireSafeSegment(profile)
        val existing = fs.list("$base/$profile").firstOrNull { it.isDir && it.path.substringAfterLast('/').equals(gameKey, true) }
        return existing?.path ?: "$base/$profile/${gameKey.uppercase()}"
    }

    /**
     * Keys (prod.keys, title.keys) go to the yuzu-family `keys` folder next to `config` and `nand` in Eden's data
     * folder. Firmware is not placed: it is installed from inside Eden, and this module doesn't know the NAND's
     * registered-content layout well enough to write into it. Nothing on Linux (vault sync is Android-only for now).
     */
    override fun vaultTarget(fs: Fs, d: Detected, category: String, name: String): String? =
        if (category == "keys" && linux == null) "${d.dataRoot}/keys" else null

    override fun vaultFolderIsTarget(category: String) = category == "keys"

    private fun avatarProfile(fs: Fs, d: Detected): String? =
        fs.list("${nandOf(d)}/system/save/8000000000000010/su/avators").asSequence()
            .map { it.path.substringAfterLast('/').substringBeforeLast('.') }
            .firstOrNull { hex32.matches(it) }?.uppercase()

    private companion object {
        const val OVERRIDE = "override"
        const val FLATPAK = "flatpak:"
        const val XDG = "xdg"
        const val INSTALL = "install"
        const val LINUX_PACKAGE = "eden"
    }
}
