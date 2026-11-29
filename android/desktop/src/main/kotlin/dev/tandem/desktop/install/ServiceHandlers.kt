package dev.tandem.desktop.install

import dev.tandem.desktop.ipc.IpcMessage
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.ipc.IpcServer
import dev.tandem.desktop.service.DesktopSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The service's install-side requests, on top of [dev.tandem.desktop.ipc.ipcServerFor]'s:
 * - updateSettings: applies the settings ([update]), then makes Start at login and Tray icon take effect on this
 *   PC (unit enabled or disabled, tray autostart entry written or removed). This is the one place that happens, so
 *   the tray's Hide and the window's toggle both reach it. The tray in the running UI follows the setting itself.
 * - uninstall: removes Tandem (keeping state and backups), answers with what was kept, and only then [stop]s the
 *   service, [stopDelayMillis] later, so the answer gets out first.
 * - shutdown: [stop]s, the same way (a restart without systemd asks for this before any signal).
 * checkUpdate stays unanswered here (`not_supported`) until the updater registers it.
 */
fun registerInstallHandlers(
    server: IpcServer,
    settings: () -> DesktopSettings,
    update: (DesktopSettings) -> Unit,
    installer: Installer,
    scope: CoroutineScope,
    stop: () -> Unit,
    stopDelayMillis: Long = 500,
    log: (String) -> Unit = ::println,
) {
    server.on(IpcRequest.UpdateSettings::class) { req ->
        val old = settings()
        update(req.settings)
        val new = req.settings
        withContext(Dispatchers.IO) {
            if (old.startAtLogin != new.startAtLogin && !installer.setStartAtLogin(new.startAtLogin)) {
                log("couldn't turn start at login ${if (new.startAtLogin) "on" else "off"}")
            }
            if (old.trayIcon != new.trayIcon) {
                try {
                    installer.setTrayAutostart(new.trayIcon)
                } catch (e: java.io.IOException) {
                    log("couldn't ${if (new.trayIcon) "write" else "remove"} the tray autostart entry (${e.message})")
                }
            }
        }
        null
    }
    server.on(IpcRequest.Shutdown::class) {
        log("asked to exit")
        scope.launch {
            delay(stopDelayMillis)
            stop()
        }
        null
    }
    server.on(IpcRequest.Uninstall::class) {
        val kept = withContext(Dispatchers.IO) { installer.uninstall(stopNow = false) }
        log("uninstalled; kept ${kept.joinToString()}")
        scope.launch {
            delay(stopDelayMillis)
            stop()
        }
        IpcMessage.Uninstalled(kept.map { it.path })
    }
}
