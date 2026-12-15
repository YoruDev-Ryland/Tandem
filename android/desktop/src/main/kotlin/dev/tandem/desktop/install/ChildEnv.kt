package dev.tandem.desktop.install

import java.io.File

/**
 * Removes what this AppImage's runtime and its Java launcher put in the environment, so nothing Tandem starts
 * inherits it. `_JPACKAGE_LAUNCHER` makes another Tandem's launcher pass its arguments to Java itself ("ui" becomes
 * a main class, "--version" Java's version); LD_LIBRARY_PATH points into this AppImage's mount, which goes away with
 * this process; APPDIR, APPIMAGE, ARGV0 and OWD describe this AppImage, not the program started.
 */
fun cleanChildEnv(env: MutableMap<String, String>) {
    val appDir = env["APPDIR"]?.takeIf { it.isNotEmpty() }
    for (k in listOf("_JPACKAGE_LAUNCHER", "APPDIR", "APPIMAGE", "ARGV0", "OWD")) env.remove(k)
    val kept = env["LD_LIBRARY_PATH"].orEmpty().split(':')
        .filter { it.isNotEmpty() && (appDir == null || !(it == appDir || it.startsWith(appDir + File.separator))) }
    if (kept.isEmpty()) env.remove("LD_LIBRARY_PATH") else env["LD_LIBRARY_PATH"] = kept.joinToString(":")
}

/** Every program Tandem starts goes through this: a process for [cmd] with [cleanChildEnv] applied. */
fun childProcess(cmd: List<String>): ProcessBuilder = ProcessBuilder(cmd).also { cleanChildEnv(it.environment()) }
