package dev.tandem.desktop.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.service.DesktopSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsPageTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = org.junit.rules.TemporaryFolder()

    private fun open(cmds: FakeCommands, opener: FakeOpener = FakeOpener(), picked: String? = null) {
        rule.setContent {
            TandemTheme(true) {
                SettingsPage(Fx.synced(), "Home server", testEnv(opener = opener).copy(picker = { picked }), { cmds.sent += it }, onBack = {})
            }
        }
    }

    @Test fun `settings toggle sends updateSettings`() {
        val cmds = FakeCommands()
        open(cmds)
        rule.onNodeWithText("Write incoming saves automatically").performClick()
        rule.onNodeWithText("Tray icon").performClick()
        rule.waitForIdle()
        assertEquals(
            listOf<IpcRequest>(
                IpcRequest.UpdateSettings(DesktopSettings(autoApply = false)),
                IpcRequest.UpdateSettings(DesktopSettings(trayIcon = false)),
            ),
            cmds.sent.toList(),
        )
    }

    @Test fun `auto update toggle sends updateSettings`() {
        val cmds = FakeCommands()
        open(cmds)
        rule.onNodeWithText("Updates install by themselves").assertExists()
        rule.onNodeWithText("Install updates automatically").performClick()
        rule.waitForIdle()
        assertEquals(listOf<IpcRequest>(IpcRequest.UpdateSettings(DesktopSettings(autoUpdate = false))), cmds.sent.toList())
    }

    @Test fun `the version row says updates wait when automatic installs are off`() {
        rule.setContent {
            TandemTheme(true) {
                SettingsPage(Fx.synced().copy(settings = DesktopSettings(autoUpdate = false)), "Home server", testEnv(), {}, onBack = {})
            }
        }
        rule.onNodeWithText("Updates wait for Check now").assertExists()
        rule.onNodeWithText("Off", substring = false).assertExists()
    }

    @Test fun `change folder sends the picked folder`() {
        val cmds = FakeCommands()
        val eden = tmp.newFolder("games", "eden").also { java.io.File(it, "nand").mkdirs() }
        open(cmds, picked = eden.path)
        rule.onNodeWithText("Change folder").performClick()
        rule.waitUntil(5_000) { cmds.sent.isNotEmpty() }
        assertEquals(listOf<IpcRequest>(IpcRequest.UpdateSettings(DesktopSettings(edenFolder = eden.path))), cmds.sent.toList())
    }

    @Test fun `change folder refuses a folder without nand and says so`() {
        val cmds = FakeCommands()
        // The nand folder itself: deliveries would land in nand/nand/user/save.
        val nand = tmp.newFolder("games", "eden", "nand")
        open(cmds, picked = nand.path)
        rule.onNodeWithText("Change folder").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("No Eden data here: pick the folder that contains nand.")).fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
        assertEquals(emptyList<IpcRequest>(), cmds.sent.toList())
    }

    @Test fun `sign out and uninstall ask once more first`() {
        val cmds = FakeCommands()
        open(cmds)
        rule.onNodeWithText("Sign out").performClick()
        rule.waitForIdle()
        assertEquals(emptyList<IpcRequest>(), cmds.sent.toList())
        rule.onNodeWithText("Sign out now").performClick()
        rule.onNodeWithText("Uninstall Tandem").performClick()
        rule.onNodeWithText("Uninstall now").performClick()
        rule.waitForIdle()
        assertEquals(listOf(IpcRequest.SignOut, IpcRequest.Uninstall), cmds.sent.toList())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun `arrows move the focus row, enter activates it, esc goes back`() {
        val cmds = FakeCommands()
        var backs = 0
        rule.setContent { TandemTheme(true) { SettingsPage(Fx.synced(), "Home server", testEnv(), { cmds.sent += it }, onBack = { backs++ }) } }
        rule.waitForIdle()
        rule.onRoot().performKeyInput { pressKey(Key.DirectionDown); pressKey(Key.Enter) }
        rule.waitForIdle()
        assertEquals(listOf<IpcRequest>(IpcRequest.UpdateSettings(DesktopSettings(notifications = false))), cmds.sent.toList())
        rule.onRoot().performKeyInput { pressKey(Key.DirectionUp); pressKey(Key.Enter) }
        rule.waitForIdle()
        assertEquals(IpcRequest.UpdateSettings(DesktopSettings(autoApply = false)), cmds.sent.last())
        rule.onRoot().performKeyInput { pressKey(Key.Escape) }
        rule.waitForIdle()
        assertEquals(1, backs)
    }

    @Test fun `the page shows the mockup's rows`() {
        open(FakeCommands())
        for (t in listOf("Syncing", "Emulators", "Account", "About", "Notifications", "Start at login", "Shown",
            "Home server", "192.168.1.10:8080", "This PC", "Version 0.2.0", "Check now",
            "Removes the service and menu entry. Your saves stay.", "Open web UI ↗")) {
            rule.onNodeWithText(t).assertExists()
        }
    }
}
