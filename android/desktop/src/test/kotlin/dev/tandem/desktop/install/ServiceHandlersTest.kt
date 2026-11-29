package dev.tandem.desktop.install

import dev.tandem.desktop.ipc.IpcClient
import dev.tandem.desktop.ipc.IpcMessage
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.ipc.IpcServer
import dev.tandem.desktop.service.DesktopPaths
import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.ServiceState
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The service's install-side requests, over a real socket, with a temp home and a fake systemctl. */
class ServiceHandlersTest {
    private lateinit var root: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ran = CopyOnWriteArrayList<List<String>>()
    private val logs = CopyOnWriteArrayList<String>()
    @Volatile private var systemctlFails = false

    @Before fun setUp() { root = Files.createTempDirectory(Path.of("/tmp"), "svc").toFile() }
    @After fun tearDown() { scope.cancel(); root.deleteRecursively() }

    private val paths get() = DesktopPaths(File(root, ".local/state/tandem"), File(root, ".local/share/tandem"), File(root, "run"), root)

    private fun state(s: DesktopSettings = DesktopSettings()) = ServiceState(
        signedIn = true, serverUrl = null, deviceName = null, online = null, lastCheckMillis = null, pausedUntilMillis = null,
        revoked = false, needsYou = emptyList(), waiting = emptyList(), recent = emptyList(), emulators = emptyList(),
        settings = s, appVersion = "0.2.0")

    private class Running(val client: IpcClient, val flow: MutableStateFlow<ServiceState>, val installer: Installer, val stops: AtomicInteger)

    private fun start(): Running {
        val download = File(root, "Tandem.AppImage").apply { writeText("x") }
        val installer = Installer(root, download, run = { ran += it; if (systemctlFails) 1 else 0 }, paths = paths, spawn = {}, versionOf = { null },
            env = emptyMap(), log = { logs += it })
        installer.install(startAtLogin = true, tray = true, menuEntry = true)
        ran.clear()
        val flow = MutableStateFlow(state())
        val server = IpcServer(paths.runtime.toPath(), flow, "0.2.0", { logs += it })
        val stops = AtomicInteger()
        registerInstallHandlers(server, settings = { flow.value.settings }, update = { flow.value = flow.value.copy(settings = it) },
            installer = installer, scope = scope, stop = { stops.incrementAndGet() }, stopDelayMillis = 50, log = { logs += it })
        scope.launch { server.run() }
        val client = IpcClient(server.socket, minBackoffMillis = 20, maxBackoffMillis = 100) { logs += it }
        scope.launch { client.run() }
        await("connected") { client.connected.value }
        return Running(client, flow, installer, stops)
    }

    private fun await(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what; log: $logs")
            Thread.sleep(10)
        }
    }

    @Test fun `uninstall handler replies with kept paths`() = runBlocking {
        val r = start()
        val reply = r.client.call(IpcRequest.Uninstall)
        assertEquals(IpcMessage.Uninstalled(listOf(paths.state.path, File(paths.data, "backups").path)), reply)
        assertFalse(File(root, ".local/share/tandem/Tandem.AppImage").exists())
        assertFalse(File(root, ".config/systemd/user/tandem.service").exists())
        // Disabled first; stopped only after the reply is out.
        assertEquals(listOf("systemctl", "--user", "disable", "tandem"), ran.first())
        await("stopped") { r.stops.get() == 1 }
    }

    @Test fun `startAtLogin off disables the unit and tray off removes the autostart entry`() = runBlocking {
        val r = start()
        r.client.send(IpcRequest.UpdateSettings(DesktopSettings(startAtLogin = false, trayIcon = false)))
        await("settings applied") { !r.flow.value.settings.trayIcon }
        await("unit disabled") { ran.contains(listOf("systemctl", "--user", "disable", "tandem")) }
        assertFalse(File(root, ".config/autostart/tandem-tray.desktop").exists())
        // The service keeps running: nothing stopped it.
        assertFalse(ran.any { "stop" in it || "--now" in it })

        r.client.send(IpcRequest.UpdateSettings(DesktopSettings(startAtLogin = true, trayIcon = true)))
        await("tray entry back") { File(root, ".config/autostart/tandem-tray.desktop").exists() }
        await("unit enabled") { ran.contains(listOf("systemctl", "--user", "enable", "tandem")) }
    }

    @Test fun `other settings don't touch the install`() = runBlocking {
        val r = start()
        r.client.send(IpcRequest.UpdateSettings(DesktopSettings(autoApply = false)))
        await("settings applied") { !r.flow.value.settings.autoApply }
        assertTrue(ran.isEmpty())
    }

    @Test fun `check update is answered as not available yet`() = runBlocking {
        val r = start()
        val reply = r.client.call(IpcRequest.CheckUpdate)
        assertTrue("$reply", reply is IpcMessage.Error && reply.code == "not_supported")
    }

    @Test fun `a shutdown request stops the service`() = runBlocking {
        val r = start()
        assertTrue(dev.tandem.desktop.install.requestShutdown(File(paths.runtime, "ui.sock")))
        await("stopped") { r.stops.get() == 1 }
        assertTrue(ran.isEmpty())
    }

    @Test fun `a toggle whose systemctl fails is logged`() = runBlocking {
        val r = start()
        systemctlFails = true
        r.client.send(IpcRequest.UpdateSettings(DesktopSettings(startAtLogin = false)))
        await("logged") { logs.any { it == "couldn't turn start at login off" } }
        assertTrue(logs.toString(), logs.contains("systemctl --user disable tandem failed (exit 1)"))
    }
}
