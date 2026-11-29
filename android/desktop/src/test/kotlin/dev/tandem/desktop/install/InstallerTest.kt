package dev.tandem.desktop.install

import dev.tandem.desktop.service.DesktopPaths
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import javax.imageio.ImageIO
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The installer against a temp $HOME and a fake systemctl: nothing here touches the real home or systemd. */
class InstallerTest {
    private lateinit var home: File
    private lateinit var download: File
    private val ran = mutableListOf<List<String>>()
    private val spawned = mutableListOf<List<String>>()

    @Before fun setUp() {
        home = Files.createTempDirectory("tandem-home").toFile()
        download = File(home, "Downloads/Tandem-x86_64.AppImage").apply { parentFile.mkdirs(); writeText("appimage v1") }
    }

    @After fun tearDown() { home.deleteRecursively() }

    private fun paths() = DesktopPaths(
        state = File(home, ".local/state/tandem"), data = File(home, ".local/share/tandem"),
        runtime = File(home, "run/tandem"), home = home)

    private fun installer(
        appImage: File? = download,
        systemctl: (List<String>) -> Int = { 0 },
        versions: Map<String, String> = emptyMap(),
        env: Map<String, String> = emptyMap(),
        cgroup: String? = "0::/user.slice/user-1000.slice/session-2.scope\n",
        spawn: (List<String>) -> Unit = { spawned += it },
    ) = Installer(home, appImage, run = { ran += it; if (it.firstOrNull() == "systemctl") systemctl(it) else 0 },
        paths = paths(), spawn = spawn, versionOf = { f -> versions[f.readText()] }, env = env, selfCgroup = { cgroup })

    private val installed get() = File(home, ".local/share/tandem/Tandem.AppImage")
    private val unit get() = File(home, ".config/systemd/user/tandem.service")
    private val trayEntry get() = File(home, ".config/autostart/tandem-tray.desktop")
    private val serviceEntry get() = File(home, ".config/autostart/tandem-service.desktop")
    private val menuEntry get() = File(home, ".local/share/applications/tandem.desktop")
    private val icon get() = File(home, ".local/share/icons/hicolor/scalable/apps/dev.tandem.Tandem.svg")
    private val oldIcon get() = File(home, ".local/share/icons/hicolor/256x256/apps/tandem.png")

    @Test fun `install writes unit, desktop entries and icon`() {
        oldIcon.apply { parentFile.mkdirs(); writeText("an earlier build's icon") }
        installer().install(startAtLogin = true, tray = true, menuEntry = true)
        assertFalse("the earlier build's icon is gone", oldIcon.exists())

        assertEquals("appimage v1", installed.readText())
        assertTrue(PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(installed.toPath()))
        val u = unit.readText()
        assertTrue(u, u.contains("ExecStart=${installed.path} service\n"))
        assertTrue(u, u.contains("Restart=on-failure\n"))
        assertTrue(u, u.contains("WantedBy=default.target\n"))
        val tray = trayEntry.readText()
        assertTrue(tray, tray.contains("Exec=${installed.path} ui --tray\n"))
        val menu = menuEntry.readText()
        for (line in listOf("[Desktop Entry]", "Type=Application", "Name=Tandem", "Comment=Sync emulator saves",
            "Exec=${installed.path} ui", "Icon=dev.tandem.Tandem", "Categories=Utility;Game;", "Terminal=false")) {
            assertTrue("$line in\n$menu", menu.lines().contains(line))
        }
        // The brand mark (a filled block beside an outlined one), under a name no icon theme ships: "tandem" is
        // taken by another app's icon in some themes, which then shows instead of ours.
        val svg = icon.readText()
        assertEquals(String(Installer::class.java.getResourceAsStream("/tandem.svg")!!.readBytes()), svg)
        assertTrue(svg, svg.contains("fill-rule=\"evenodd\""))
        assertFalse(serviceEntry.exists())
        assertEquals(listOf(
            listOf("systemctl", "--user", "daemon-reload"),
            listOf("systemctl", "--user", "enable", "--now", "tandem"),
        ), ran)
        assertTrue(spawned.isEmpty())
        // No leftovers from the atomic writes.
        assertEquals(listOf("Tandem.AppImage"), installed.parentFile.list()!!.toList())
    }

    @Test fun `install without systemd uses an autostart entry`() {
        installer(systemctl = { 127 }).install(startAtLogin = true, tray = true, menuEntry = true)

        assertFalse(unit.exists())
        val svc = serviceEntry.readText()
        assertTrue(svc, svc.contains("Exec=${installed.path} service\n"))
        assertTrue(trayEntry.exists())
        // The service starts now, from the installed copy.
        assertEquals(listOf(listOf(installed.path, "service")), spawned)
    }

    @Test fun `install is idempotent`() {
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        val first = listOf(unit, trayEntry, menuEntry).map { it.readText() }
        ran.clear()
        i.install(startAtLogin = true, tray = true, menuEntry = true)

        assertEquals(first, listOf(unit, trayEntry, menuEntry).map { it.readText() })
        assertEquals(listOf("tandem.service"), unit.parentFile.list()!!.toList())
        assertEquals(listOf("tandem-tray.desktop"), trayEntry.parentFile.list()!!.toList())
        assertEquals(listOf("tandem.desktop"), menuEntry.parentFile.list()!!.toList())
        assertEquals(listOf("Tandem.AppImage"), installed.parentFile.list()!!.toList())
        assertEquals(listOf(
            listOf("systemctl", "--user", "daemon-reload"),
            listOf("systemctl", "--user", "enable", "--now", "tandem"),
        ), ran)
    }

    @Test fun `install from the installed copy itself keeps it`() {
        installer().install(startAtLogin = true, tray = true, menuEntry = true)
        installer(appImage = installed).install(startAtLogin = true, tray = false, menuEntry = true)
        assertEquals("appimage v1", installed.readText())
        assertFalse(trayEntry.exists())
    }

    @Test fun `install with nothing at login starts the service without enabling it`() {
        installer().install(startAtLogin = false, tray = false, menuEntry = false)

        assertTrue(unit.exists())
        assertFalse(trayEntry.exists())
        assertFalse(menuEntry.exists())
        assertEquals(listOf(
            listOf("systemctl", "--user", "daemon-reload"),
            listOf("systemctl", "--user", "disable", "tandem"),
            listOf("systemctl", "--user", "start", "tandem"),
        ), ran)
    }

    @Test fun `startAtLogin off disables the unit, on enables it`() {
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        ran.clear()
        i.setStartAtLogin(false)
        i.setStartAtLogin(true)
        assertEquals(listOf(listOf("systemctl", "--user", "disable", "tandem"), listOf("systemctl", "--user", "enable", "tandem")), ran)
        assertTrue(unit.exists())
    }

    @Test fun `startAtLogin without systemd adds and removes the service entry`() {
        val i = installer(systemctl = { 1 })
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        i.setStartAtLogin(false)
        assertFalse(serviceEntry.exists())
        i.setStartAtLogin(true)
        assertTrue(serviceEntry.exists())
    }

    @Test fun `tray off removes the autostart entry`() {
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        i.setTrayAutostart(false)
        assertFalse(trayEntry.exists())
        i.setTrayAutostart(true)
        assertTrue(trayEntry.readText().contains("ui --tray"))
    }

    @Test fun `settings do nothing while Tandem isn't installed`() {
        val i = installer()
        i.setStartAtLogin(true)
        i.setTrayAutostart(true)
        assertTrue(ran.isEmpty())
        assertFalse(trayEntry.exists())
    }

    @Test fun `uninstall keeps state and backups`() {
        val p = paths()
        File(p.state, "state.json").apply { parentFile.mkdirs(); writeText("{}") }
        File(p.data, "backups/eden/save.bin").apply { parentFile.mkdirs(); writeText("old save") }
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        ran.clear()
        oldIcon.apply { parentFile.mkdirs(); writeText("an earlier build's icon") }

        val kept = i.uninstall()
        assertFalse("the earlier build's icon is gone", oldIcon.exists())

        assertEquals(listOf(p.state, File(p.data, "backups")), kept)
        for (f in listOf(installed, unit, trayEntry, serviceEntry, menuEntry, icon)) assertFalse("$f is gone", f.exists())
        assertEquals("{}", File(p.state, "state.json").readText())
        assertEquals("old save", File(p.data, "backups/eden/save.bin").readText())
        assertEquals(listOf(
            listOf("systemctl", "--user", "disable", "--now", "tandem"),
            listOf("systemctl", "--user", "daemon-reload"),
        ), ran)
        assertNull(i.installedVersion())
    }

    @Test fun `uninstall removes the updater's files and the cache, never state or backups`() {
        val p = paths()
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        val part = File(installed.parentFile, ".tandem-update-2001.part").apply { writeText("half a download") }
        val updateJson = File(p.state, "update.json").apply { parentFile.mkdirs(); writeText("{}") }
        val cache = File(p.data, "cache").apply { File(this, "blobs/ab").apply { parentFile.mkdirs(); writeText("x") } }
        val state = File(p.state, "state.json").apply { writeText("{}") }
        val key = File(p.state, "device.key").apply { writeText("k") }
        val backup = File(p.data, "backups/eden/save.bin").apply { parentFile.mkdirs(); writeText("old save") }

        i.uninstall()

        for (f in listOf(part, updateJson, cache)) assertFalse("$f is gone", f.exists())
        for (f in listOf(state, key, backup)) assertTrue("$f stays", f.exists())
    }

    @Test fun `uninstall from the service itself leaves stopping for later`() {
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        ran.clear()
        i.uninstall(stopNow = false)
        assertEquals(listOf(listOf("systemctl", "--user", "disable", "tandem"), listOf("systemctl", "--user", "daemon-reload")), ran)
    }

    @Test fun `upgrade replaces the installed copy and keeps the entries`() {
        val i = installer(versions = mapOf("appimage v1" to "0.1.0", "appimage v2" to "0.2.0"))
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        assertEquals("0.1.0", i.installedVersion())
        val newer = File(home, "Downloads/new.AppImage").apply { writeText("appimage v2") }
        ran.clear()

        i.upgradeFrom(newer)

        assertEquals("0.2.0", i.installedVersion())
        assertTrue(trayEntry.exists() && menuEntry.exists() && unit.exists())
        assertEquals(listOf(listOf("systemctl", "--user", "daemon-reload")), ran)
        assertEquals(listOf("Tandem.AppImage"), installed.parentFile.list()!!.toList())
    }

    @Test fun `paths with spaces are quoted`() {
        val odd = File(home, "my home")
        val i = Installer(odd, download, run = { ran += it; 0 }, spawn = {}, versionOf = { null }, env = emptyMap())
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        val inst = File(odd, ".local/share/tandem/Tandem.AppImage").path
        assertTrue(File(odd, ".config/systemd/user/tandem.service").readText().contains("ExecStart=\"$inst\" service\n"))
        assertTrue(File(odd, ".local/share/applications/tandem.desktop").readText().contains("Exec=\"$inst\" ui\n"))
    }

    @Test fun `the update repo override reaches the unit`() {
        val i = Installer(home, download, run = { 0 }, paths = paths(), spawn = {}, versionOf = { null },
            env = mapOf("TANDEM_UPDATE_REPO" to "someone/fork", "TANDEM_SECRET" to "x"))
        i.install(startAtLogin = true, tray = false, menuEntry = false)
        val u = unit.readText()
        assertTrue(u, u.contains("Environment=TANDEM_UPDATE_REPO=someone/fork\n"))
        assertFalse(u, u.contains("SECRET"))
    }

    @Test fun `non-default XDG folders reach the unit, so the service sees the UI's folders`() {
        val i = Installer(home, download, run = { 0 }, paths = paths(), spawn = {}, versionOf = { null },
            env = mapOf(
                "XDG_DATA_HOME" to "/srv/u/data",
                "XDG_CONFIG_HOME" to File(home, ".config").path,   // the default: no line
                "XDG_STATE_HOME" to "/srv/u/my state",             // can't go into the unit as is: skipped
            ))
        i.install(startAtLogin = true, tray = false, menuEntry = false)
        val u = unit.readText()
        assertTrue(u, u.contains("Environment=XDG_DATA_HOME=/srv/u/data\n"))
        assertFalse(u, u.contains("XDG_CONFIG_HOME"))
        assertFalse(u, u.contains("XDG_STATE_HOME"))
        val relative = Installer(home, download, run = { 0 }, paths = paths(), spawn = {}, versionOf = { null },
            env = mapOf("XDG_DATA_HOME" to "relative/data"))
        relative.install(startAtLogin = true, tray = false, menuEntry = false)
        assertFalse(unit.readText().contains("XDG_DATA_HOME"))
    }

    @Test fun `the update restart exit counts as a success that restarts`() {
        installer().install(startAtLogin = true, tray = false, menuEntry = false)
        val u = unit.readText()
        assertTrue(u, u.contains("Restart=on-failure\nRestartSec=5\n"))
        assertTrue(u, u.contains("SuccessExitStatus=75\n"))
        assertTrue(u, u.contains("RestartForceExitStatus=75\n"))
    }

    // ---- restarting without systemd ----

    private fun noSystemd(holder: () -> Long?, askShutdown: () -> Boolean, signalled: MutableList<Long>, logs: MutableList<String>,
                          cmdline: (Long) -> List<String>? = ::procCmdline) =
        Installer(home, download, run = { if (it.firstOrNull() == "systemctl") 1 else 0 }, paths = paths(), spawn = { spawned += it },
            versionOf = { null }, env = emptyMap(), log = { logs += it }, askShutdown = askShutdown,
            holderOf = { holder() }, cmdlineOf = cmdline, signal = { signalled += it }, stopWaitMillis = 300)

    @Test fun `a restart without systemd asks the service to exit first`() {
        var holder: Long? = 4242
        val signalled = mutableListOf<Long>()
        val i = noSystemd({ holder }, askShutdown = { holder = null; true }, signalled, mutableListOf())
        i.install(startAtLogin = true, tray = false, menuEntry = false)
        spawned.clear()

        assertTrue(i.restartService(File(home, "run/service.lock")))
        assertTrue("no signal was needed", signalled.isEmpty())
        assertEquals(listOf(listOf(installed.path, "service")), spawned)
    }

    @Test fun `a restart never signals a process that isn't a Tandem service`() {
        val other = ProcessBuilder("sleep", "30").start()
        try {
            val signalled = mutableListOf<Long>()
            val logs = mutableListOf<String>()
            val i = noSystemd({ other.pid() }, askShutdown = { false }, signalled, logs)
            i.install(startAtLogin = true, tray = false, menuEntry = false)
            spawned.clear()

            assertFalse(i.restartService(File(home, "run/service.lock")))
            assertTrue(signalled.isEmpty())
            assertTrue(other.isAlive)
            assertTrue(spawned.isEmpty())
            assertTrue(logs.toString(), logs.any { it.contains("isn't a Tandem service") && it.contains("sleep") })
        } finally {
            other.destroyForcibly()
        }
    }

    @Test fun `a restart never signals this process`() {
        val me = ProcessHandle.current().pid()
        val signalled = mutableListOf<Long>()
        // Even when its command line would pass.
        val i = noSystemd({ me }, askShutdown = { false }, signalled, mutableListOf(),
            cmdline = { listOf("/tmp/.mount_x/bin/Tandem", "service") })
        i.install(startAtLogin = true, tray = false, menuEntry = false)
        assertFalse(i.restartService(File(home, "run/service.lock")))
        assertTrue(signalled.isEmpty())
    }

    @Test fun `a Tandem service that ignores the request is signalled`() {
        installer(systemctl = { 1 }).install(startAtLogin = true, tray = false, menuEntry = false)
        spawned.clear()
        var holder: Long? = 4242
        val signalled = mutableListOf<Long>()
        val i = Installer(home, download, run = { 1 }, paths = paths(), spawn = { spawned += it }, versionOf = { null },
            env = emptyMap(), askShutdown = { true }, holderOf = { holder }, cmdlineOf = { listOf(installed.path, "service") },
            signal = { signalled += it; holder = null }, stopWaitMillis = 200)
        // The request goes unheeded; the signal is what frees the lock.
        assertTrue(i.restartService(File(home, "run/service.lock")))
        assertEquals(listOf(4242L), signalled)
        assertEquals(listOf(listOf(installed.path, "service")), spawned)
    }

    @Test fun `what counts as a Tandem service`() {
        assertTrue(isTandemService(listOf(installed.path, "service"), installed))
        assertTrue(isTandemService(listOf("/tmp/.mount_Tandem1/bin/Tandem", "service"), installed))
        assertTrue(isTandemService(listOf("/usr/bin/java", "-cp", "x.jar", "dev.tandem.desktop.MainKt", "service"), installed))
        assertFalse(isTandemService(listOf("/tmp/.mount_Tandem1/bin/Tandem", "ui"), installed))
        assertFalse(isTandemService(listOf("/usr/bin/sleep", "service"), installed))
        assertFalse(isTandemService(listOf("service"), installed))
    }

    @Test fun `failing systemctl calls are logged`() {
        val logs = mutableListOf<String>()
        val i = Installer(home, download, run = { if (it.getOrNull(2) == "disable") 1 else 0 }, paths = paths(), spawn = {},
            versionOf = { null }, env = emptyMap(), log = { logs += it })
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        assertFalse(i.setStartAtLogin(false))
        assertTrue(logs.toString(), logs.contains("systemctl --user disable tandem failed (exit 1)"))
    }

    @Test fun `an upgrade can move a checked download into place`() {
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        val ready = File(installed.parentFile, ".tandem-update-2001.part").apply { writeText("appimage v2") }
        i.upgradeFrom(ready, move = true)
        assertEquals("appimage v2", installed.readText())
        assertFalse(ready.exists())
        assertEquals("rwxr-xr-x", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(installed.toPath())))
    }

    @Test fun `under the unit the service exits non-zero for systemd to restart it, without systemctl`() {
        var failing = false
        val i = installer(systemctl = { if (failing) 1 else 0 },
            cgroup = "0::/user.slice/user-1000.slice/user@1000.service/app.slice/tandem.service\n")
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        assertTrue(unit.exists())
        failing = true   // systemctl would fail now: it isn't called at all
        ran.clear(); spawned.clear()
        assertEquals(SelfRestart.ExitForSystemd(75), i.restartSelf())
        assertTrue(ran.toString(), ran.isEmpty())
        assertTrue(spawned.isEmpty())
        // The unit restarts a non-zero exit, after a pause (so a failing new copy can't spin).
        assertTrue(unit.readText().contains("Restart=on-failure\nRestartSec=5\n"))
    }

    @Test fun `the unit's cgroup also counts as running under it`() {
        val i = installer(cgroup = "0::/user.slice/user-1000.slice/user@1000.service/app.slice/tandem.service\n")
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        assertEquals(SelfRestart.ExitForSystemd(), i.restartSelf())
    }

    @Test fun `an inherited INVOCATION_ID isn't the unit when the cgroup is another one`() {
        // Plasma starts autostart apps as transient services: the tray and its children inherit INVOCATION_ID.
        val i = installer(env = mapOf("INVOCATION_ID" to "abc123"),
            cgroup = "0::/user.slice/user-1000.slice/user@1000.service/app.slice/app-tandem\\x2dtray@123.service\n")
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        spawned.clear()
        assertEquals(SelfRestart.ExitNow, i.restartSelf())
        assertEquals("/bin/sh", spawned.single().first())
    }

    @Test fun `a unit this process doesn't run under gets a starter that waits for it to exit`() {
        val i = installer()
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        spawned.clear()
        assertEquals(SelfRestart.ExitNow, i.restartSelf())
        val pid = ProcessHandle.current().pid()
        assertEquals(listOf(listOf("/bin/sh", "-c", "while kill -0 $pid 2>/dev/null; do sleep 0.2; done; exec \"\$0\" service", installed.path)), spawned)
    }

    @Test fun `without systemd the service leaves a starter that waits for it to exit`() {
        val i = installer(systemctl = { 1 })
        i.install(startAtLogin = true, tray = true, menuEntry = true)
        assertFalse(unit.exists())
        spawned.clear()
        assertEquals(SelfRestart.ExitNow, i.restartSelf())
        assertEquals("/bin/sh", spawned.single().first())
    }

    @Test fun `when no starter can run the service stays up`() {
        val i = installer(systemctl = { 1 }, spawn = { throw java.io.IOException("no /bin/sh") })
        // install's own fallback spawn would throw too: put the copy in place by hand.
        installed.apply { parentFile.mkdirs(); writeText("appimage v2") }
        assertEquals(SelfRestart.Stay("the new service couldn't be started (no /bin/sh)"), i.restartSelf())
        assertEquals(SelfRestart.Stay("Tandem isn't installed"), installer().also { installed.delete() }.restartSelf())
    }
}
