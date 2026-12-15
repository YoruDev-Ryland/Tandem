package dev.tandem.desktop.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.service.DesktopSettings
import dev.tandem.desktop.service.ServiceState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Change folder picked a folder with no `nand` in it. */
const val NO_EDEN_HERE = "No Eden data here: pick the folder that contains nand."

/**
 * Settings (the setup mockup's last panel): Syncing, Emulators, Account, About. A toggle sends the whole settings
 * with one field changed (`updateSettings`); the value shown is the service's, so it changes when the service
 * answers. Sign out and Uninstall ask once more on the row itself before they act.
 */
@Composable
fun SettingsPage(
    state: ServiceState,
    serverName: String?,
    env: WindowEnv,
    run: (IpcRequest) -> Unit,
    onBack: () -> Unit,
    problem: String? = null,
    /** Check now; the window asks and shows the answer in [checkNote]. */
    onCheck: () -> Unit = { run(IpcRequest.CheckUpdate) },
    /** What the last Check now came back with, when it wasn't an update (e.g. "Couldn't check: …"). */
    checkNote: String? = null,
    /** Whether [checkNote] says something went wrong (red) or is just the answer ("Up to date (0.2.0)"). */
    checkFault: Boolean = true,
    /** Uninstall now (after the row's confirm). */
    onUninstall: () -> Unit = { run(IpcRequest.Uninstall) },
) {
    val c = LocalTandem.current
    val scope = rememberCoroutineScope()
    val s = state.settings
    val first = remember { FocusRequester() }
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmUninstall by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf(false) }
    var folderProblem by remember { mutableStateOf<String?>(null) }
    fun set(n: DesktopSettings) = run(IpcRequest.UpdateSettings(n))
    fun onOff(b: Boolean) = if (b) "On" else "Off"
    val url = state.serverUrl

    Page(
        onBack = onBack,
        initialFocus = first,
        bar = {
            BarItem("Back", onBack)
            BarSpace()
            if (url != null) BarItem("Open web UI ↗", { env.opener.open(url.trimEnd('/')) })
        },
    ) {
        T("Settings", TandemType.title, c.ink, Modifier.padding(horizontal = RowInset))
        if (problem != null) Line(problem, TandemType.body, c.fault, top = 10.dp)

        SectionHead("Syncing")
        ItemRow({ set(s.copy(autoApply = !s.autoApply)) }, focus = first) { ink ->
            T("Write incoming saves automatically", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T(onOff(s.autoApply), TandemType.action, ink.ink, Modifier.alignByBaseline())
        }
        ItemRow({ set(s.copy(notifications = !s.notifications)) }) { ink ->
            T("Notifications", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T("Waiting saves, conflicts, problems", TandemType.body, ink.ink2, Modifier.alignByBaseline())
            T(onOff(s.notifications), TandemType.action, ink.ink, Modifier.alignByBaseline())
        }
        ItemRow({ set(s.copy(startAtLogin = !s.startAtLogin)) }) { ink ->
            T("Start at login", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T(onOff(s.startAtLogin), TandemType.action, ink.ink, Modifier.alignByBaseline())
        }
        ItemRow({ set(s.copy(trayIcon = !s.trayIcon)) }) { ink ->
            T("Tray icon", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T(if (s.trayIcon) "Shown" else "Hidden", TandemType.action, ink.ink, Modifier.alignByBaseline())
        }

        SectionHead("Emulators")
        val eden = state.emulators.firstOrNull { it.id == "eden" }
        val folder = eden?.folder ?: s.edenFolder
        ItemRow({
            scope.launch {
                val picked = withContext(Dispatchers.IO) { env.picker.pick(folder) } ?: return@launch
                // Eden's data folder holds nand: anything else (nand itself, a save folder) would misplace deliveries.
                if (!withContext(Dispatchers.IO) { File(picked, "nand").isDirectory }) { folderProblem = NO_EDEN_HERE; return@launch }
                folderProblem = null
                if (picked != s.edenFolder) set(s.copy(edenFolder = picked))
            }
        }) { ink ->
            T("Eden", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T(folder?.let { tilde(it, env.home) } ?: "not found", TandemType.mono, ink.ink3, Modifier.alignByBaseline(), maxLines = 1)
            T("Change folder", TandemType.action, ink.ink, Modifier.alignByBaseline())
        }
        folderProblem?.let { Line(it, TandemType.body, c.fault, top = 6.dp) }

        SectionHead("Account")
        ItemRow({ if (confirmSignOut) { confirmSignOut = false; run(IpcRequest.SignOut) } else confirmSignOut = true }) { ink ->
            T(serverName ?: "Server", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline(), maxLines = 1)
            if (confirmSignOut) T("Stops syncing here. Your saves stay.", TandemType.body, ink.ink2, Modifier.alignByBaseline())
            else T(url?.let(::hostOf) ?: "", TandemType.mono, ink.ink3, Modifier.alignByBaseline(), maxLines = 1)
            T(if (confirmSignOut) "Sign out now" else "Sign out", TandemType.action, if (confirmSignOut) ink.fault else ink.ink, Modifier.alignByBaseline())
        }
        ItemRow({ url?.let { env.opener.open(it.trimEnd('/') + "/devices") } }) { ink ->
            T("This PC", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T(state.deviceName ?: "", TandemType.body, ink.ink2, Modifier.alignByBaseline(), maxLines = 1)
            T("Rename ↗", TandemType.action, ink.ink, Modifier.alignByBaseline())
        }

        SectionHead("About")
        ItemRow({ checked = true; onCheck() }) { ink ->
            T("Version ${state.appVersion}", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            val update = state.update
            val note = when {
                checkNote != null -> checkNote
                update != null -> update.text
                checked -> "Checking for an update"
                s.autoUpdate -> "Updates install by themselves"
                else -> "Updates wait for Check now"
            }
            val fault = if (checkNote != null) checkFault else update?.failed == true
            T(note, TandemType.body, if (fault) ink.fault else ink.ink2, Modifier.alignByBaseline())
            T("Check now", TandemType.action, ink.ink, Modifier.alignByBaseline())
        }
        ItemRow({ set(s.copy(autoUpdate = !s.autoUpdate)) }) { ink ->
            T("Install updates automatically", TandemType.rowPrimary, ink.ink, Modifier.weight(1f).alignByBaseline())
            T(onOff(s.autoUpdate), TandemType.action, ink.ink, Modifier.alignByBaseline())
        }
        ItemRow({ if (confirmUninstall) { confirmUninstall = false; onUninstall() } else confirmUninstall = true }) { ink ->
            T("Uninstall Tandem", TandemType.rowPrimary, ink.fault, Modifier.weight(1f).alignByBaseline())
            T("Removes the service and menu entry. Your saves stay.", TandemType.body, ink.ink2, Modifier.alignByBaseline())
            if (confirmUninstall) T("Uninstall now", TandemType.action, ink.fault, Modifier.alignByBaseline())
        }
    }
}
