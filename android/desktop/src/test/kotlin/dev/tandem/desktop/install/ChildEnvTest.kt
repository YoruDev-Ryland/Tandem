package dev.tandem.desktop.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ChildEnvTest {
    private fun clean(vararg kv: Pair<String, String>) = mutableMapOf(*kv).also { cleanChildEnv(it) }

    @Test fun `what this AppImage and its Java launcher set doesn't reach what it starts`() {
        // _JPACKAGE_LAUNCHER makes the next Tandem's launcher hand "ui" or "--version" to Java itself.
        val env = clean(
            "_JPACKAGE_LAUNCHER" to "0", "APPDIR" to "/tmp/.mount_TandemX", "APPIMAGE" to "/home/me/Tandem.AppImage",
            "ARGV0" to "/home/me/Tandem.AppImage", "OWD" to "/home/me",
            "LD_LIBRARY_PATH" to ":/tmp/.mount_TandemX/lib/app", "HOME" to "/home/me", "WAYLAND_DISPLAY" to "wayland-1",
        )
        assertEquals(mapOf("HOME" to "/home/me", "WAYLAND_DISPLAY" to "wayland-1"), env)
    }

    @Test fun `library paths the session had are kept`() {
        val env = clean("APPDIR" to "/tmp/.mount_TandemX", "LD_LIBRARY_PATH" to "/opt/lib:/tmp/.mount_TandemX/lib/app::/usr/local/lib")
        assertEquals("/opt/lib:/usr/local/lib", env["LD_LIBRARY_PATH"])
        assertFalse("APPDIR" in env)
    }

    @Test fun `every program Tandem starts goes through childProcess`() {
        val offenders = java.io.File("src/main/kotlin").walk().filter { it.isFile && it.name.endsWith(".kt") && it.name != "ChildEnv.kt" }
            .filter { "ProcessBuilder(" in it.readText() }.map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
    }
}
