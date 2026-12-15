package dev.tandem.desktop.tray

import dev.tandem.desktop.ipc.IPC_PROTOCOL
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.ipc.IpcUnavailableException
import dev.tandem.desktop.service.NeedsYou
import dev.tandem.desktop.service.ServiceState
import dev.tandem.desktop.service.Waiting
import dev.tandem.desktop.ui.FakeCommands
import dev.tandem.desktop.ui.FakeOpener
import dev.tandem.desktop.ui.Fx
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrayModelTest {
    private fun model(s: ServiceState?, connected: Boolean = true, protocol: Int? = IPC_PROTOCOL) =
        trayModel(s, connected, protocol, Fx.now, Fx.zone)

    private fun labels(m: TrayModel) = m.items.map { (it as? TrayItem.Action)?.label ?: "—" }
    private fun item(m: TrayModel, a: TrayAction) = m.items.filterIsInstance<TrayItem.Action>().single { it.action == a }

    private val oneWaiting = listOf(Waiting("Pokémon Sword", "Odin 3", Fx.now - 60_000))

    @Test fun `synced`() {
        val m = model(Fx.synced())
        assertEquals(TrayIcon.Synced, m.icon)
        assertEquals("Synced", m.statusLine)
        assertEquals("checked 2 min ago", m.subLine)
        assertEquals(
            listOf("Open Tandem", "Open web UI", "Sync now", "Pause syncing for 1 hour", "—", "Hide tray icon"),
            labels(m),
        )
        assertEquals("Syncing keeps running without it.", item(m, TrayAction.HideTray).note)
        assertTrue(m.items.filterIsInstance<TrayItem.Action>().all { it.enabled })
    }

    @Test fun `waiting`() {
        val m = model(Fx.synced().copy(waiting = oneWaiting))
        assertEquals(TrayIcon.Waiting, m.icon)
        assertEquals("Waiting for Eden to close", m.statusLine)
        assertEquals("1 save · checked 2 min ago", m.subLine)
    }

    @Test fun `needs you`() {
        // The mockup's moment: one conflict and one save waiting.
        val m = model(Fx.busy())
        assertEquals(TrayIcon.Fault, m.icon)
        assertEquals("1 save to choose", m.statusLine)
        assertEquals("1 waiting for Eden · checked 2 min ago", m.subLine)
    }

    @Test fun `paused`() {
        val m = model(Fx.synced().copy(pausedUntilMillis = Fx.at(2026, 11, 28, 22, 20), waiting = oneWaiting))
        assertEquals(TrayIcon.Off, m.icon)
        assertEquals("Paused until 22:20", m.statusLine)
        assertEquals(
            listOf("Open Tandem", "Open web UI", "Sync now", "Resume syncing", "—", "Hide tray icon"),
            labels(m),
        )
        // An expired pause is no pause.
        val expired = model(Fx.synced().copy(pausedUntilMillis = Fx.now - 1))
        assertEquals(TrayIcon.Synced, expired.icon)
        assertEquals("Pause syncing for 1 hour", labels(expired)[3])
    }

    @Test fun `not connected`() {
        for (m in listOf(model(Fx.synced(), connected = false, protocol = null), model(null, connected = false, protocol = null))) {
            assertEquals(TrayIcon.Fault, m.icon)
            assertEquals("Not syncing", m.statusLine)
            assertEquals("The background service isn't running", m.subLine)
            assertFalse(item(m, TrayAction.SyncNow).enabled)
            assertFalse(item(m, TrayAction.Pause).enabled)
            assertTrue(item(m, TrayAction.OpenWindow).enabled)
            assertTrue(item(m, TrayAction.HideTray).enabled)
        }
        // No state ever: no server to open either.
        assertFalse(item(model(null, connected = false, protocol = null), TrayAction.OpenWebUi).enabled)
    }

    @Test fun `signed out and others`() {
        val out = model(Fx.synced().copy(signedIn = false, serverUrl = null))
        assertEquals(TrayIcon.Off, out.icon)
        assertEquals("Signed out", out.statusLine)
        assertEquals("Open Tandem to sign in", out.subLine)
        assertFalse(item(out, TrayAction.OpenWebUi).enabled)
        assertFalse(item(out, TrayAction.SyncNow).enabled)

        val removed = model(Fx.synced().copy(revoked = true))
        assertEquals(TrayIcon.Off, removed.icon)
        assertEquals("This PC was removed from your account", removed.subLine)

        val offline = model(Fx.synced().copy(online = false))
        assertEquals(TrayIcon.Waiting, offline.icon)
        assertEquals("Can't reach the server", offline.statusLine)

        val updated = model(Fx.synced(), connected = false, protocol = IPC_PROTOCOL + 1)
        assertEquals(TrayIcon.Waiting, updated.icon)
        assertEquals("Tandem was updated, restarting", updated.statusLine)
        assertFalse(item(updated, TrayAction.SyncNow).enabled)
    }

    @Test fun `menu actions send their requests`() = runBlocking {
        val commands = FakeCommands()
        val opener = FakeOpener()
        var opened = 0
        val c = TrayController(commands, opener, openWindow = { opened++ }, scope = this, onHide = {})
        c.perform(TrayAction.OpenWindow, Fx.synced())
        c.perform(TrayAction.OpenWebUi, Fx.synced())
        c.perform(TrayAction.SyncNow, Fx.synced())
        c.perform(TrayAction.Pause, Fx.synced())
        c.perform(TrayAction.Resume, Fx.synced())
        c.join()
        assertEquals(1, opened)
        assertEquals(listOf(Fx.url), opener.opened)
        assertEquals(listOf(IpcRequest.SyncNow, IpcRequest.Pause(3_600_000), IpcRequest.Resume), commands.sent.toList())
    }

    @Test fun `hide tray icon updates settings`() = runBlocking {
        val commands = FakeCommands()
        var hidden = 0
        val c = TrayController(commands, FakeOpener(), openWindow = {}, scope = this, onHide = { hidden++ })
        c.perform(TrayAction.HideTray, Fx.synced())
        c.join()
        assertEquals(listOf(IpcRequest.UpdateSettings(Fx.synced().settings.copy(trayIcon = false))), commands.sent.toList())
        assertEquals(1, hidden)
    }

    @Test fun `hide still hides when the service can't be told`() = runBlocking {
        var hidden = 0
        val failing = dev.tandem.desktop.ui.Commands { throw IpcUnavailableException("down") }
        val c = TrayController(failing, FakeOpener(), openWindow = {}, scope = this, onHide = { hidden++ })
        c.perform(TrayAction.HideTray, Fx.synced())
        c.perform(TrayAction.HideTray, null)
        c.perform(TrayAction.SyncNow, Fx.synced()) // logged, not thrown
        c.join()
        assertEquals(2, hidden)
    }

    @Test fun `the tray removes itself on hide and follows the setting`() = runBlocking {
        val state = MutableStateFlow<ServiceState?>(Fx.synced())
        val connected = MutableStateFlow(true)
        val protocol = MutableStateFlow<Int?>(IPC_PROTOCOL)
        val surface = FakeSurfaces()
        val commands = FakeCommands()
        val tray = Tray(
            state, connected, protocol, commands, FakeOpener(), openWindow = {},
            surfaces = surface, clock = { Fx.now }, zone = Fx.zone, io = Dispatchers.Default,
        )
        val job = launch { tray.run() }
        withTimeout(5_000) { tray.visible.first { it } }
        withTimeout(5_000) { while (surface.models.isEmpty()) kotlinx.coroutines.delay(10) }
        assertEquals("Synced", surface.models.last().statusLine)

        // A state change reaches the open menu.
        state.value = Fx.busy()
        withTimeout(5_000) { while (surface.models.last().statusLine != "1 save to choose") kotlinx.coroutines.delay(10) }

        // Hide: the setting goes to the service and the icon goes away at once.
        surface.lastHandler!!.invoke(TrayAction.HideTray)
        withTimeout(5_000) { tray.visible.first { !it } }
        withTimeout(5_000) { while (surface.closed < 1) kotlinx.coroutines.delay(10) }
        assertEquals(IpcRequest.UpdateSettings(Fx.busy().settings.copy(trayIcon = false)), commands.sent.single())

        // The service confirms it; later the window turns the tray back on, and it comes back.
        state.value = Fx.busy().copy(settings = Fx.busy().settings.copy(trayIcon = false))
        kotlinx.coroutines.delay(100)
        assertFalse(tray.visible.value)
        state.value = Fx.busy()
        withTimeout(5_000) { tray.visible.first { it } }
        withTimeout(5_000) { while (surface.opened < 2) kotlinx.coroutines.delay(10) }
        job.cancel()
        job.join()
        assertEquals(2, surface.closed)
    }

    @Test fun `no tray host keeps the app working`() = runBlocking {
        val tray = Tray(
            MutableStateFlow(Fx.synced()), MutableStateFlow(true), MutableStateFlow(IPC_PROTOCOL), FakeCommands(),
            FakeOpener(), openWindow = {}, surfaces = TraySurfaces { _, _ -> null }, clock = { Fx.now }, zone = Fx.zone,
            io = Dispatchers.Default,
        )
        val job = launch { tray.run() }
        kotlinx.coroutines.delay(100)
        assertTrue(job.isActive)
        job.cancel()
    }
}

/** Records what the tray shows instead of putting it on the session bus. */
class FakeSurfaces : TraySurfaces {
    val models = CopyOnWriteArrayList<TrayModel>()
    @Volatile var opened = 0
    @Volatile var closed = 0
    @Volatile var lastHandler: ((TrayAction) -> Unit)? = null

    override fun open(onAction: (TrayAction) -> Unit, onActivate: () -> Unit): TraySurface {
        opened++
        lastHandler = onAction
        return object : TraySurface {
            override fun update(model: TrayModel) { models += model }
            override fun close() { closed++ }
        }
    }
}
