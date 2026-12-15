package dev.tandem.desktop.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.tandem.desktop.ipc.IpcMessage
import dev.tandem.desktop.ipc.IpcRequest
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Requests whose answer the window shows: Uninstall and Check now. */
class RepliesTest {
    @get:Rule val rule = createComposeRule()

    private class Answering(val answer: (IpcRequest) -> IpcMessage?) : Commands {
        val sent = CopyOnWriteArrayList<IpcRequest>()
        override suspend fun send(r: IpcRequest) { sent += r }
        override suspend fun call(r: IpcRequest): IpcMessage? { sent += r; return answer(r) }
    }

    private fun openSettings(cmds: Commands, onQuit: () -> Unit = {}) {
        rule.setContent {
            TandemTheme(true) { WindowContent(Fx.synced(), Link.Connected, testEnv().copy(onQuit = onQuit), cmds) }
        }
        rule.onNodeWithText("Settings").performClick()
        rule.waitForIdle()
    }

    @Test fun `uninstall shows where the saves stay, then quits`() {
        val cmds = Answering { IpcMessage.Uninstalled(listOf("/home/me/.local/state/tandem", "/home/me/.local/share/tandem/backups")) }
        var quits = 0
        openSettings(cmds) { quits++ }
        rule.onNodeWithText("Uninstall Tandem").performClick()
        rule.onNodeWithText("Uninstall now").performClick()
        rule.waitUntil(5_000) { cmds.sent.isNotEmpty() }
        rule.onNodeWithText("Removed. Your saves stay where Eden keeps them. Tandem's settings and backups are kept in ~/.local/state/tandem and ~/.local/share/tandem/backups.")
            .assertExists()
        rule.onNodeWithText("This PC stays paired. Remove it in the web UI under Devices.").assertExists()
        rule.onNodeWithText("Close").performClick()
        rule.waitForIdle()
        assertEquals(1, quits)
        assertEquals(listOf<IpcRequest>(IpcRequest.Uninstall), cmds.sent.toList())
    }

    @Test fun `uninstall that fails says so`() {
        openSettings(Answering { IpcMessage.Error("internal_error") })
        rule.onNodeWithText("Uninstall Tandem").performClick()
        rule.onNodeWithText("Uninstall now").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Couldn't uninstall: internal_error") == 1 }
    }

    @Test fun `check now shows a reply that isn't success`() {
        openSettings(Answering { IpcMessage.Error("not_supported", "not available yet") })
        rule.onNodeWithText("Check now").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Couldn't check: not available yet") == 1 }
    }

    @Test fun `check now shows the service's answer`() {
        openSettings(Answering { IpcMessage.UpdateCheck("Up to date (0.2.0)") })
        rule.onNodeWithText("Check now").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Up to date (0.2.0)") == 1 }
    }

    @Test fun `the updater's own note shows on the version row`() {
        rule.setContent {
            TandemTheme(true) {
                WindowContent(Fx.synced().copy(update = dev.tandem.desktop.service.UpdateNote("0.2.1 wasn't installed: its signature doesn't match", failed = true)),
                    Link.Connected, testEnv(), Answering { null })
            }
        }
        rule.onNodeWithText("Settings").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("0.2.1 wasn't installed: its signature doesn't match") == 1 }
    }

    @Test fun `check now with no answer says so`() {
        openSettings(Answering { null })
        rule.onNodeWithText("Check now").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTextCount("Couldn't check: the service didn't answer") == 1 }
    }
}

private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(t: String): Int =
    onAllNodes(androidx.compose.ui.test.hasText(t)).fetchSemanticsNodes().size
