package dev.tandem.desktop.install

import java.io.File

/**
 * What a notification's buttons start, from the service. The service starts at login before the desktop has put
 * DISPLAY / WAYLAND_DISPLAY into the user manager, and what it starts lives in tandem.service's cgroup (so it dies
 * with every update, restart and uninstall). So: a running UI is asked over its `window.sock` first (it has the
 * session's environment); else the command runs in its own transient unit (`systemd-run --user`, with the manager's
 * current environment); else (no systemd-run) it is started directly. ExitType=cgroup keeps the unit, and so a browser
 * xdg-open handed the page to, alive after xdg-open itself exits; a systemd too old for it fails the call, and the
 * command then starts directly.
 */
class NoticeLauncher(
    runtime: File,
    private val askShow: () -> Boolean = { UiInstance.askToShow(runtime) },
    private val askOpen: (String) -> Boolean = { UiInstance.askToOpen(runtime, it) },
    /** Runs a command to its end: its exit code, 127 when it can't be started. */
    private val run: (List<String>) -> Int = ::runCommand,
    private val spawn: (List<String>) -> Unit = ::spawnDetached,
    private val log: (String) -> Unit = {},
) {
    /** "Open Tandem": the running UI shows its window, else [uiCommand] starts one (null: nothing to start). */
    fun openWindow(uiCommand: List<String>?) {
        if (askShow()) return
        if (uiCommand == null) { log("couldn't open the window: no Tandem to start"); return }
        launch(uiCommand)
    }

    /** "Choose in web UI": the running UI opens [url], else xdg-open does. Only http(s) addresses. */
    fun openUrl(url: String) {
        if (!UiInstance.isWebAddress(url)) return
        if (askOpen(url)) return
        launch(listOf("xdg-open", url))
    }

    private fun launch(cmd: List<String>) {
        val code = run(SYSTEMD_RUN + cmd)
        if (code == 0) return
        log("systemd-run couldn't start ${cmd.first()} (exit $code); starting it directly")
        try {
            spawn(cmd)
        } catch (e: Exception) {
            log("couldn't start ${cmd.first()} (${e.message})")
        }
    }
}

internal val SYSTEMD_RUN = listOf("systemd-run", "--user", "--collect", "--quiet", "--property=ExitType=cgroup")
