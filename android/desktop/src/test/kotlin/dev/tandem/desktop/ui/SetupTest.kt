package dev.tandem.desktop.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.tandem.desktop.ipc.IpcRequest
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

    @Test fun `setup pairs as linux and finishes with the choices`() {
        serve { r ->
            when (r.url.encodedPath) {
                "/v1/server-info" -> json("""{"name":"Home","protocol":1,"registrationOpen":false,"version":"0.1.4"}""")
                "/v1/pairing/redeem" -> json("""{"userId":"u","deviceId":"dev1","deviceKey":"secret"}""")
                "/v1/web/games" -> json("""[{"emulatorId":"eden","gameKey":"0100A","installedOn":[],"saveItemId":"s1","stateCount":0,"openConflict":false},
                    {"emulatorId":"eden","gameKey":"0100B","installedOn":[],"saveItemId":"s2","stateCount":0,"openConflict":false}]""")
                else -> MockResponse.Builder().code(404).build()
            }
        }
        val cmds = FakeCommands()
        val finished = CopyOnWriteArrayList<SetupChoices>()
        rule.setContent {
            TandemTheme(true) {
                SetupFlow(testEnv(onFinish = { finished += it }), cmds, currentSettings = { DesktopSettings() }, onCancel = null)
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
        assertEquals(IpcRequest.SetCredentials(base(), "secret", "Desktop", "dev1"), cmds.sent[0])
        assertEquals(IpcRequest.UpdateSettings(DesktopSettings(startAtLogin = true, trayIcon = false)), cmds.sent[1])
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
