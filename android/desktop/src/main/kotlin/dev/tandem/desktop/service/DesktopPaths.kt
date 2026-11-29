package dev.tandem.desktop.service

import java.io.File

/**
 * Where the desktop client keeps its files: [state] (`$XDG_STATE_HOME/tandem`: state.json, device.key, pause.json,
 * settings.json), [data] (`$XDG_DATA_HOME/tandem`: local backups), [runtime] (`$XDG_RUNTIME_DIR/tandem`: the UI
 * socket), and [home]. [dataHome] and [configHome] are the XDG base folders themselves, where Eden keeps its own.
 */
data class DesktopPaths(
    val state: File,
    val data: File,
    val runtime: File,
    val home: File,
    val dataHome: File = data.absoluteFile.parentFile ?: File(home, ".local/share"),
    val configHome: File = File(home, ".config"),
) {
    companion object {
        /** XDG base directories from [env]; a relative or empty XDG value is ignored, as the spec says. */
        fun fromEnv(env: Map<String, String> = System.getenv()): DesktopPaths {
            val home = File(env["HOME"]?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"))
            fun xdg(name: String, default: File): File =
                env[name]?.takeIf { it.startsWith("/") }?.let(::File) ?: default
            val state = xdg("XDG_STATE_HOME", File(home, ".local/state"))
            val dataHome = xdg("XDG_DATA_HOME", File(home, ".local/share"))
            val configHome = xdg("XDG_CONFIG_HOME", File(home, ".config"))
            // No runtime dir (rare: no systemd-logind session): a folder of the state dir stands in.
            val runtime = env["XDG_RUNTIME_DIR"]?.takeIf { it.startsWith("/") }?.let { File(it, "tandem") } ?: File(state, "tandem/run")
            return DesktopPaths(File(state, "tandem"), File(dataHome, "tandem"), runtime, home, dataHome, configHome)
        }
    }
}
