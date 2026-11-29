package dev.tandem.desktop.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import dev.tandem.desktop.ipc.IpcRequest
import dev.tandem.desktop.service.NeedsYou
import dev.tandem.desktop.service.Waiting
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class StatusSheetTest {
    @get:Rule val rule = createComposeRule()

    private fun title(s: dev.tandem.desktop.service.ServiceState?, link: Link = Link.Connected) =
        statusTitle(s, link, Fx.now, Fx.zone)

    @Test fun `statusTitle says the most urgent thing`() {
        val ok = Fx.synced()
        val one = NeedsYou("conflict", "A", "/a")
        val waits = listOf(Waiting("B", "Thor", Fx.now))
        val paused = Fx.at(2026, 11, 28, 22, 5)
        val table = listOf(
            title(ok, Link.NotConnected) to ("Not syncing" to Tone.Fault),
            title(null) to ("Not syncing" to Tone.Fault),
            title(ok.copy(revoked = true)) to ("Signed out" to Tone.Fault),
            title(ok.copy(signedIn = false)) to ("Signed out" to Tone.Fault),
            title(ok.copy(needsYou = listOf(one))) to ("1 save to choose" to Tone.Fault),
            title(ok.copy(needsYou = listOf(one, one, one))) to ("3 saves to choose" to Tone.Fault),
            title(ok.copy(pausedUntilMillis = paused, waiting = waits)) to ("Paused until 22:05" to Tone.Wait),
            title(ok.copy(waiting = waits, online = false)) to ("Waiting for Eden to close" to Tone.Wait),
            title(ok.copy(online = false)) to ("Can't reach the server" to Tone.Wait),
            title(ok) to ("Synced" to Tone.Ink),
            // An expired pause is no pause.
            title(ok.copy(pausedUntilMillis = Fx.now - 1)) to ("Synced" to Tone.Ink),
            // Revoked outranks a choice; a choice outranks a pause.
            title(ok.copy(revoked = true, needsYou = listOf(one))) to ("Signed out" to Tone.Fault),
            title(ok.copy(needsYou = listOf(one), pausedUntilMillis = paused)) to ("1 save to choose" to Tone.Fault),
        )
        for ((got, want) in table) assertEquals(want, got)
    }

    @Test fun `empty sections are hidden`() {
        rule.setContent { TandemTheme(true) { WindowContent(Fx.synced(Fx.recent), Link.Connected, testEnv(), FakeCommands()) } }
        rule.onNodeWithText("Synced").assertExists()
        rule.onNodeWithText("Recent").assertExists()
        rule.onNodeWithText("Emulators on this PC").assertExists()
        rule.onNodeWithText("Needs you").assertDoesNotExist()
        rule.onNodeWithText("Waiting for Eden to close").assertDoesNotExist()
    }

    @Test fun `every section shows in order when it has rows`() {
        rule.setContent { TandemTheme(true) { WindowContent(Fx.busy(), Link.Connected, testEnv(), FakeCommands()) } }
        val tops = listOf("Needs you", "Waiting for Eden to close", "Recent", "Emulators on this PC").map {
            rule.onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top
        }
        assertEquals(tops.sorted(), tops)
        rule.onNodeWithText("1 save to choose").assertExists()
    }

    @Test fun `choose opens the web page path`() {
        val opener = FakeOpener()
        rule.setContent { TandemTheme(true) { WindowContent(Fx.busy(), Link.Connected, testEnv(opener = opener), FakeCommands()) } }
        rule.onNodeWithText("Choose ↗").performClick()
        rule.waitForIdle()
        assertEquals(listOf("${Fx.url}/games/eden/0100453019AA8000/conflict"), opener.opened)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun `enter on the focus row activates it`() {
        val opener = FakeOpener()
        rule.setContent { TandemTheme(true) { WindowContent(Fx.busy(), Link.Connected, testEnv(opener = opener), FakeCommands()) } }
        rule.waitForIdle()
        rule.onRoot().performKeyInput { pressKey(Key.Enter) }
        rule.waitForIdle()
        assertEquals(listOf("${Fx.url}/games/eden/0100453019AA8000/conflict"), opener.opened)
    }

    @Test fun `not connected shows Start syncing`() {
        val service = FakeService()
        rule.setContent { TandemTheme(true) { WindowContent(Fx.synced(), Link.NotConnected, testEnv(service = service), FakeCommands()) } }
        rule.onNodeWithText("Not syncing").assertExists()
        rule.onNodeWithText("Tandem isn't syncing").assertExists()
        rule.onNodeWithText("Start syncing").performClick()
        rule.waitUntil(5_000) { service.starts == 1 }
    }

    @Test fun `a protocol mismatch says it restarts`() {
        rule.setContent { TandemTheme(true) { WindowContent(Fx.synced(), Link.Mismatch, testEnv(), FakeCommands()) } }
        rule.onNodeWithText("Tandem was updated, restarting").assertExists()
    }

    @Test fun `sync now and open web UI`() {
        val opener = FakeOpener()
        val cmds = FakeCommands()
        rule.setContent { TandemTheme(true) { WindowContent(Fx.synced(), Link.Connected, testEnv(opener = opener), cmds) } }
        rule.onNodeWithText("Sync now").performClick()
        rule.onNodeWithText("Open web UI ↗").performClick()
        rule.waitForIdle()
        assertEquals(listOf<IpcRequest>(IpcRequest.SyncNow), cmds.sent.toList())
        assertEquals(listOf(Fx.url), opener.opened)
    }

    @Test fun `paused offers resume`() {
        val cmds = FakeCommands()
        rule.setContent {
            TandemTheme(true) { WindowContent(Fx.synced().copy(pausedUntilMillis = Fx.now + 600_000), Link.Connected, testEnv(), cmds) }
        }
        rule.onNodeWithText("Paused until 21:30").assertExists()
        rule.onNodeWithText("Resume").performClick()
        rule.waitForIdle()
        assertEquals(listOf<IpcRequest>(IpcRequest.Resume), cmds.sent.toList())
    }

    @Test fun `times read as today, yesterday and a date`() {
        assertEquals("21:14", clockText(Fx.at(2026, 11, 28, 21, 14), Fx.now, Fx.zone))
        assertEquals("Yesterday 18:40", clockText(Fx.at(2026, 11, 27, 18, 40), Fx.now, Fx.zone))
        assertEquals("Nov 19, 22:14", clockText(Fx.at(2026, 11, 19, 22, 14), Fx.now, Fx.zone))
        assertEquals("checked 2 min ago", checkedText(Fx.now - 2 * 60_000, Fx.now, Fx.zone))
        assertEquals("checked just now", checkedText(Fx.now - 20_000, Fx.now, Fx.zone))
        assertEquals("not checked yet", checkedText(null, Fx.now, Fx.zone))
    }
}
