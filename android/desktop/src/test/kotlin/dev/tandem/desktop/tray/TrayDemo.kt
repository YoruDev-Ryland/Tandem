package dev.tandem.desktop.tray

import dev.tandem.desktop.ipc.IPC_PROTOCOL
import dev.tandem.desktop.service.ServiceState
import dev.tandem.desktop.ui.Commands
import dev.tandem.desktop.ui.Fx
import dev.tandem.desktop.ui.UrlOpener
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Puts the real tray on the session bus with a fake state (no service, no socket, nothing of the owner's), for
 * looking at: runs only with TANDEM_TRAY_DEMO=<seconds per state>; what the menu does is logged to
 * TANDEM_TRAY_LOG (`TANDEM_TRAY_DEMO=10 TANDEM_TRAY_LOG=/tmp/x.log ./gradlew :desktop:test --tests '*TrayDemo*'`).
 */
class TrayDemo {
    private val seconds = System.getenv("TANDEM_TRAY_DEMO")?.toLongOrNull()
    private val logFile = System.getenv("TANDEM_TRAY_LOG")?.let(::File)

    private fun log(line: String) {
        println(line)
        logFile?.appendText(line + "\n")
    }

    /** The four marks at every size, on a dark and a light panel, 4x: with TANDEM_RENDER_DIR set. */
    @Test fun renderIcons() {
        val dir = System.getenv("TANDEM_RENDER_DIR")
        assumeTrue(dir != null)
        val scale = 4
        val rows = listOf(IconPalette.Dark to 0xFF1E1F22.toInt(), IconPalette.Light to 0xFFEFF0F1.toInt())
        val cell = 56
        val img = java.awt.image.BufferedImage(TrayIcon.entries.size * ICON_SIZES.size * cell * scale, rows.size * cell * scale,
            java.awt.image.BufferedImage.TYPE_INT_ARGB)
        rows.forEachIndexed { r, (palette, bg) ->
            for (y in 0 until cell * scale) for (x in 0 until img.width) img.setRGB(x, r * cell * scale + y, bg)
            var col = 0
            for (icon in TrayIcon.entries) for (size in ICON_SIZES) {
                val px = renderIcon(icon, size, palette)
                val ox = col * cell * scale + (cell - size) / 2 * scale
                val oy = r * cell * scale + (cell - size) / 2 * scale
                for (y in 0 until size * scale) for (x in 0 until size * scale) {
                    val v = px[(y / scale) * size + x / scale]
                    if (v != 0) img.setRGB(ox + x, oy + y, v)
                }
                col++
            }
        }
        javax.imageio.ImageIO.write(img, "png", File(dir, "tray-icons.png"))
    }

    @Test fun demo() = runBlocking {
        assumeTrue(seconds != null)
        val states: List<Pair<String, ServiceState>> = listOf(
            "synced" to Fx.synced(),
            "waiting" to Fx.synced().copy(waiting = Fx.busy().waiting),
            "needs-you" to Fx.busy(),
            "paused" to Fx.synced().copy(pausedUntilMillis = System.currentTimeMillis() + 3_600_000),
        )
        val state = MutableStateFlow<ServiceState?>(states[0].second)
        val tray = Tray(
            state, MutableStateFlow(true), MutableStateFlow(IPC_PROTOCOL),
            commands = Commands { log("send $it") },
            opener = UrlOpener { log("open $it") },
            openWindow = { log("open window") },
            surfaces = SniTraySurfaces(log = ::log),
            zone = Fx.zone, log = ::log,
        )
        val job = launch { tray.run() }
        for ((name, s) in states) {
            log("state $name")
            state.value = s.copy(lastCheckMillis = System.currentTimeMillis() - 2 * 60_000)
            delay(seconds!! * 1000)
        }
        log("done")
        job.cancel()
    }
}
