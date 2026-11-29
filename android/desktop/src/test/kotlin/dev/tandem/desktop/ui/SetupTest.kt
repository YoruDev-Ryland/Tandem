package dev.tandem.desktop.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.tandem.desktop.ipc.IpcRequest
import kotlinx.coroutines.delay
import dev.tandem.desktop.service.DesktopSettings
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalTestApi::class)
class SetupTest {
    @get:Rule val rule = createComposeRule()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Before fun setUp() { server = MockWebServer() }
    @After fun tearDown() { server.close() }

    private fun serve(answer: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse { requests += request; return answer(request) }
        }
        server.start()
    }

    private fun base() = server.url("/").toString().trimEnd('/')

    private fun json(body: String) = MockResponse.Builder().code(200).body(body).build()

    private fun fields() = rule.onAllNodes(hasSetTextAction())

    @Test fun `setup refuses a server that does not answer server-info`() {
        serve { MockResponse.Builder().code(404).body("not here").build() }
        rule.setContent { TandemTheme(true) { SetupFlow(testEnv(), FakeCommands(), currentSettings = { null }, onCancel = null) } }
        fields()[0].performTextInput(base())
        rule.onNodeWithText("Next").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("isn't a Tandem server", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("1 of 4").assertExists()
        rule.onNodeWithText("Pair this PC").assertDoesNotExist()
        val r = requests.first()
        assertEquals("/v1/server-info", r.url.encodedPath)
        assertEquals("1", r.headers["Tandem-Protocol"])
    }

    @Test fun `setup refuses an address nothing answers at`() {
        rule.setContent { TandemTheme(true) { SetupFlow(testEnv(), FakeCommands(), currentSettings = { null }, onCancel = null) } }
        fields()[0].performTextInput("http://127.0.0.1:9")
        rule.onNodeWithText("Next").performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Can't reach", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("1 of 4").assertExists()
    }

    private fun servePairing() = serve { r ->
        when (r.url.encodedPath) {
            "/v1/server-info" -> json("""{"name":"Home","protocol":1,"registrationOpen":false,"version":"0.1.4"}""")
            "/v1/pairing/redeem" -> json("""{"userId":"u","deviceId":"dev1","deviceKey":"secret"}""")
            "/v1/web/games" -> json("""[{"emulatorId":"eden","gameKey":"0100A","installedOn":[],"saveItemId":"s1","stateCount":0,"openConflict":false},
                {"emulatorId":"eden","gameKey":"0100B","installedOn":[],"saveItemId":"s2","stateCount":0,"openConflict":false}]""")
            else -> MockResponse.Builder().code(404).build()
        }
    }

    @Test fun `the choices still reach the service when signing in ends the setup screen`() {
        servePairing()
        var state by mutableStateOf(Fx.synced().copy(signedIn = false, serverUrl = null, deviceName = null))
        val sent = CopyOnWriteArrayList<IpcRequest>()
        // The service as it really answers: setCredentials makes it report signed in (which removes the setup
        // screen) before the send has returned.
        val cmds = Commands { r ->
            sent += r
            if (r is IpcRequest.SetCredentials) { state = state.copy(signedIn = true, serverUrl = r.url, deviceName = r.deviceName) }
            delay(100)
        }
        rule.setContent { TandemTheme(true) { WindowContent(state, Link.Connected, testEnv(), cmds) } }
        fields()[0].performTextInput(base())
        rule.onNodeWithText("Next").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Pair this PC")).fetchSemanticsNodes().isNotEmpty() }
        fields()[0].performTextInput("K7Q29MAB")
        rule.onNodeWithText("Pair").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Emulators found")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Next").performClick()
        rule.onNodeWithText("Start Tandem when I log in").performClick()
        rule.onNodeWithText("Finish").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Synced")).fetchSemanticsNodes().isNotEmpty() }
        rule.waitUntil(5_000) { sent.size == 2 }
        Thread.sleep(300)
        assertEquals(
            listOf(
                IpcRequest.UpdateSettings(DesktopSettings(startAtLogin = false, trayIcon = true)),
                IpcRequest.SetCredentials(base(), "secret", "Desktop", "dev1"),
            ),
            sent.toList(),
        )
    }

    @Test fun `setup pairs as linux and finishes with the choices`() {
        servePairing()
        val cmds = FakeCommands()
        val finished = CopyOnWriteArrayList<SetupChoices>()
        val done = java.util.concurrent.atomic.AtomicInteger()
        rule.setContent {
            TandemTheme(true) {
                SetupFlow(testEnv(onFinish = { finished += it }, onSetupDone = { done.incrementAndGet() }), cmds, currentSettings = { DesktopSettings() }, onCancel = null)
            }
        }
        fields()[0].performTextInput(base())
        rule.onNodeWithText("Next").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Pair this PC")).fetchSemanticsNodes().isNotEmpty() }

        fields()[0].performTextInput("k7q29mab")
        rule.onNodeWithText("Pair").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Emulators found")).fetchSemanticsNodes().isNotEmpty() }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("The server has 2 Eden saves")).fetchSemanticsNodes().isNotEmpty() }
        val redeem = requests.first { it.url.encodedPath == "/v1/pairing/redeem" }.body!!.utf8()
        assertTrue(redeem, redeem.contains("\"platform\":\"linux\"") && redeem.contains("\"code\":\"K7Q29MAB\"") &&
            redeem.contains("\"deviceName\":\"Desktop\""))

        rule.onNodeWithText("Next").performClick()
        rule.onNodeWithText("Keep syncing in the background?").assertExists()
        rule.onNodeWithText("Show the tray icon").performClick()
        rule.onNodeWithText("Finish").performClick()
        rule.waitUntil(5_000) { cmds.sent.isNotEmpty() }
        assertEquals(listOf(SetupChoices(startAtLogin = true, trayIcon = false, menuEntry = true)), finished.toList())
        rule.waitUntil(5_000) { cmds.sent.size == 2 }
        assertEquals(IpcRequest.UpdateSettings(DesktopSettings(startAtLogin = true, trayIcon = false)), cmds.sent[0])
        assertEquals(IpcRequest.SetCredentials(base(), "secret", "Desktop", "dev1"), cmds.sent[1])
        // Signed in: the window may now hand over to the installed copy.
        rule.waitUntil(5_000) { done.get() == 1 }
    }

    @Test fun `found line names the version and the server`() {
        serve { json("""{"name":"Tandem","protocol":1,"registrationOpen":false,"version":"0.1.4"}""") }
        rule.setContent { TandemTheme(true) { SetupFlow(testEnv(), FakeCommands(), currentSettings = { null }, onCancel = null) } }
        fields()[0].performTextInput(base())
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Tandem 0.1.4", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("server name Tandem.", substring = true).assertExists()
        rule.onNodeWithText("1 of 4").assertExists()
    }

    @Test fun `server step refuses another protocol`() {
        serve { json("""{"name":"Tandem","protocol":2,"registrationOpen":false,"version":"9.0.0"}""") }
        rule.setContent { TandemTheme(true) { SetupFlow(testEnv(), FakeCommands(), currentSettings = { null }, onCancel = null) } }
        fields()[0].performTextInput(base())
        rule.onNodeWithText("Next").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("newer Tandem", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("1 of 4").assertExists()
    }
}
