package dev.tandem.desktop.ui

import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.EmulatorRow
import dev.tandem.desktop.service.NeedsYou
import dev.tandem.desktop.service.RecentEvent
import dev.tandem.desktop.service.ServiceState
import dev.tandem.desktop.service.Waiting
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/** Shared fixtures for the window tests and renders: a fixed clock in a fixed zone. */
object Fx {
    val zone: ZoneId = ZoneId.of("Europe/Berlin")
    fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()
    val now = at(2026, 11, 28, 21, 20)
    const val url = "http://192.168.1.10:8080"

    fun synced(recent: List<RecentEvent> = emptyList()) = ServiceState(
        signedIn = true, serverUrl = url, deviceName = "Desktop", online = true,
        lastCheckMillis = now - 2 * 60_000, pausedUntilMillis = null, revoked = false,
        needsYou = emptyList(), waiting = emptyList(), recent = recent,
        emulators = listOf(EmulatorRow("eden", "Eden", "/home/me/.local/share/eden", 12, false)),
        settings = DesktopSettings(), appVersion = "0.2.0",
    )

    val recent = listOf(
        RecentEvent("Pokémon Sword sent to the server", at(2026, 11, 28, 21, 14)),
        RecentEvent("Brilliant Diamond arrived from Thor", at(2026, 11, 27, 18, 40)),
    )

    fun busy() = synced(recent).copy(
        needsYou = listOf(NeedsYou("conflict", "Xenoblade Chronicles X", "/games/eden/0100453019AA8000/conflict")),
        waiting = listOf(Waiting("Pokémon Sword", "Odin 3", at(2026, 11, 28, 20, 2))),
    )
}

class FakeCommands : Commands {
    val sent = CopyOnWriteArrayList<IpcRequest>()
    override suspend fun send(r: IpcRequest) { sent += r }
}

class FakeOpener : UrlOpener {
    val opened = CopyOnWriteArrayList<String>()
    override fun open(url: String) { opened += url }
}

class FakeService : ServiceControl {
    var starts = 0
    override fun start(): String? { starts++; return null }
}

fun testEnv(
    opener: UrlOpener = FakeOpener(),
    service: ServiceControl = FakeService(),
    onFinish: (SetupChoices) -> Unit = {},
    onSetupDone: () -> Unit = {},
    detect: (String?) -> List<FoundEmulator> = { listOf(FoundEmulator("eden", "Eden", "/home/me/.local/share/eden", 12)) },
) = WindowEnv(
    opener = opener, service = service, picker = { null }, theme = FixedTheme(true),
    anonApi = { dev.tandem.app.api.ApiClient(it, null, platform = "linux") },
    keyedApi = { u, k -> dev.tandem.app.api.ApiClient(u, k, platform = "linux") },
    detect = detect, deviceName = "Desktop", clock = { Fx.now }, zone = Fx.zone, home = "/home/me",
    onFinish = onFinish, onSetupDone = onSetupDone, onQuit = {}, serverName = { "Home server" },
)
