package dev.tandem.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import dev.tandem.app.api.Api
import dev.tandem.app.model.DeviceKeyResponse
import dev.tandem.app.model.GameRow
import dev.tandem.app.model.ServerInfo
import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.ServiceState
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Renders every screen to PNG at 1x, both themes, for looking at: runs only with TANDEM_RENDER_DIR set
 * (`TANDEM_RENDER_DIR=/tmp/x ./gradlew :desktop:test --tests '*RenderScreens*'`).
 */
class RenderScreens {
    private val dir = System.getenv("TANDEM_RENDER_DIR")

    private fun shot(name: String, w: Int, h: Int, content: @Composable () -> Unit) {
        for (dark in listOf(true, false)) {
            ImageComposeScene(w, h, Density(1f)) { TandemTheme(dark) { content() } }.use { scene ->
                var t = 0L
                repeat(6) { Snapshot.sendApplyNotifications(); scene.render(t); t += 100_000_000L; Thread.sleep(30) }
                val png = scene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes
                File(dir, "$name-${if (dark) "dark" else "light"}.png").writeBytes(png)
            }
        }
    }

    private fun sheet(name: String, s: ServiceState?, link: Link = Link.Connected, h: Int = 560) =
        shot(name, 640, h) { WindowContent(s, link, testEnv(), FakeCommands()) }

    /** An Api answering setup's three calls (server-info, redeem, games) with fixed values. */
    private fun fakeApi(games: Int): Api = Proxy.newProxyInstance(Api::class.java.classLoader, arrayOf(Api::class.java)) { _, m, _ ->
        when (m.name) {
            "serverInfo" -> ServerInfo("Tandem", 1, false, "0.1.4")
            "redeemPairing", "login" -> DeviceKeyResponse("u", "d", "k")
            "games" -> List(games) { GameRow("eden", "0100$it", installedOn = emptyList(), saveItemId = "s$it", stateCount = 0, openConflict = false) }
            else -> throw UnsupportedOperationException(m.name)
        }
    } as Api

    private fun await(what: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!what()) { check(System.currentTimeMillis() < until) { "timed out" }; Thread.sleep(20) }
    }

    private fun setup(name: String, step: Int, h: Int = 470, pwd: Boolean = false) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val env = testEnv().copy(anonApi = { fakeApi(9) }, keyedApi = { _, _ -> fakeApi(9) })
        val m = SetupModel(scope, env, FakeCommands(), { DesktopSettings() }, checkAfterMillis = 0)
        m.enterUrl("http://192.168.1.10:8080")
        await { m.found != null }
        if (step >= 2) { m.next(); if (pwd) m.usePassword(true); m.enterCode("K7Q29MAB") }
        if (step >= 3) { m.next(); await { m.step == 3 && m.serverSaves != null && m.emulators != null } }
        if (step >= 4) m.next()
        shot(name, 640, h) { SetupFlow(env, FakeCommands(), { DesktopSettings() }, onCancel = null, model = m) }
        scope.cancel()
    }

    @Test fun render() {
        assumeTrue(dir != null)
        File(dir!!).mkdirs()
        sheet("sheet-synced", Fx.synced(Fx.recent))
        sheet("sheet-busy", Fx.busy(), h = 600)
        sheet("sheet-not-connected", Fx.synced(), Link.NotConnected)
        sheet("sheet-paused", Fx.synced(Fx.recent).copy(pausedUntilMillis = Fx.at(2026, 11, 28, 22, 20)))
        sheet("sheet-offline", Fx.synced(Fx.recent).copy(online = false))
        sheet("sheet-revoked", Fx.synced(Fx.recent).copy(revoked = true))
        sheet("sheet-mismatch", Fx.synced(), Link.Mismatch)
        sheet("sheet-empty", Fx.synced().copy(emulators = emptyList()))
        shot("settings", 640, 720) { SettingsPage(Fx.synced(), "Home server", testEnv(), {}, onBack = {}) }
        setup("setup-1-server", 1)
        setup("setup-2-pair", 2)
        setup("setup-2-signin", 2, pwd = true)
        setup("setup-3-emulators", 3)
        setup("setup-4-background", 4)
    }
}
