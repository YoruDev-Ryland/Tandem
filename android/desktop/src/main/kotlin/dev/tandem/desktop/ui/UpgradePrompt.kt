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
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A newer download was opened while an older Tandem is installed: "Update the installed Tandem to X?". [onUpdate]
 * replaces the installed copy (it may block; it runs off the UI thread) and returns null, or what went wrong;
 * [onOpenInstalled] leaves it as it is.
 */
@Composable
fun UpgradePrompt(version: String, installedVersion: String?, onUpdate: () -> String?, onOpenInstalled: () -> Unit, onDone: () -> Unit) {
    val c = LocalTandem.current
    val scope = rememberCoroutineScope()
    val update = remember { FocusRequester() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Page(onBack = onOpenInstalled, initialFocus = update, bar = {
        BarItem("Keep ${installedVersion ?: "the installed one"}", { if (!busy) onOpenInstalled() }, dim = true)
        BarSpace()
        BarItem(if (busy) "Updating" else "Update", {
            if (!busy) {
                busy = true
                error = null
                scope.launch {
                    val e = withContext(Dispatchers.IO) { onUpdate() }
                    busy = false
                    if (e == null) onDone() else error = e
                }
            }
        }, primary = true, focus = update)
    }) {
        T("Update the installed Tandem to $version?", TandemType.title, c.ink, Modifier.padding(horizontal = RowInset))
        Line(
            (installedVersion?.let { "This PC has Tandem $it. " } ?: "") +
                "Updating replaces it and restarts syncing. Your saves and settings stay.",
            TandemType.body, c.ink2, top = 10.dp,
        )
        error?.let { Line(it, TandemType.body, c.fault, top = 10.dp) }
    }
}

/** Shows [UpgradePrompt] in its own small window and returns when it is answered or closed. */
fun runUpgradePrompt(version: String, installedVersion: String?, theme: SystemTheme, onUpdate: () -> String?, onOpenInstalled: () -> Unit) =
    application(exitProcessOnExit = false) {
        val dark by rememberSystemDark(theme)
        Window(onCloseRequest = ::exitApplication, title = "Tandem", icon = rememberAppIcon(), state = rememberWindowState(width = 560.dp, height = 300.dp)) {
            TandemTheme(dark) {
                UpgradePrompt(version, installedVersion, onUpdate, onOpenInstalled = { onOpenInstalled(); exitApplication() },
                    onDone = ::exitApplication)
            }
        }
    }
