package dev.tandem.desktop.update

import dev.tandem.app.service.SyncActivity
import dev.tandem.app.service.SyncWork
import dev.tandem.app.update.UpdateStore
import dev.tandem.app.update.releaseJson
import dev.tandem.desktop.install.Installer
import dev.tandem.desktop.service.DesktopPaths
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Linux updater against a local stand-in for GitHub (never the real one), a throwaway Ed25519 key pair made
 * here, and a real [Installer] in a temp home with a fake systemctl.
 */
class DesktopUpdaterTest {
    private lateinit var home: File
    private lateinit var server: MockWebServer
    private val keys: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val otherKeys: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val logs = CopyOnWriteArrayList<String>()
    private val applied = CopyOnWriteArrayList<String>()
    private var auto = true
    /** What a downloaded AppImage answers to --version; null: it doesn't start. */
    private var says: String? = "0.2.1"
    private val ranVersion = CopyOnWriteArrayList<String>()

    private val newBytes = ByteArray(300_000) { (it * 31 % 251).toByte() }
    /** What the server answers, by path; a missing path is a 404. */
    private val routes = mutableMapOf<String, () -> MockResponse>()

    @Before fun setUp() {
        home = Files.createTempDirectory("tandem-upd").toFile()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                routes[request.url.encodedPath]?.invoke() ?: MockResponse.Builder().code(404).body("{}").build()
        }
        server.start()
        installer.installed.apply { parentFile.mkdirs(); writeText("old appimage") }
    }

    @After fun tearDown() { server.close(); home.deleteRecursively() }

    private val paths get() = DesktopPaths(File(home, ".local/state/tandem"), File(home, ".local/share/tandem"), File(home, "run"), home)
    private val installer by lazy { Installer(home, null, run = { 0 }, paths = paths, spawn = {}, versionOf = { null }, env = emptyMap()) }
    private val dir get() = installer.installed.parentFile

    private fun sign(bytes: ByteArray, with: KeyPair = keys): ByteArray =
        Signature.getInstance("Ed25519").apply { initSign(with.private); update(bytes) }.sign()

    private fun hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun ok(bytes: ByteArray) = MockResponse.Builder().code(200).body(okio.Buffer().write(bytes)).build()

    /** Publishes [tag] with the AppImage [bytes], its checksum, and [sig] (null: no .sig asset). */
    private fun publish(tag: String = "v0.2.1", bytes: ByteArray = newBytes, sig: ByteArray? = sign(bytes)) {
        val assets = mutableListOf(
            """{"name": "Tandem-x86_64.AppImage", "size": ${bytes.size}, "browser_download_url": "${server.url("/dl/Tandem-x86_64.AppImage")}"}""",
            """{"name": "Tandem-x86_64.AppImage.sha256", "size": 90, "browser_download_url": "${server.url("/dl/Tandem-x86_64.AppImage.sha256")}"}""",
        )
        if (sig != null) assets += """{"name": "Tandem-x86_64.AppImage.sig", "size": ${sig.size}, "browser_download_url": "${server.url("/dl/Tandem-x86_64.AppImage.sig")}"}"""
        routes["/repos/o/r/releases/latest"] = { ok(releaseJson(tag, assets.joinToString(",\n")).toByteArray()) }
        routes["/dl/Tandem-x86_64.AppImage"] = { ok(bytes) }
        routes["/dl/Tandem-x86_64.AppImage.sha256"] = { ok("${hex(bytes)}  Tandem-x86_64.AppImage\n".toByteArray()) }
        if (sig != null) routes["/dl/Tandem-x86_64.AppImage.sig"] = { ok(sig) }
    }

    private fun updater(version: String = "0.2.0") = DesktopUpdater(
        repo = "o/r",
        publicKey = keys.public,
        store = UpdateStore(File(paths.state, "update.json")),
        dir = dir,
        appVersion = version,
        autoUpdate = { auto },
        apply = { f -> applied += f.name; installer.upgradeFrom(f, move = true) },
        latestUrl = server.url("/repos/o/r/releases/latest").toString(),
        log = { logs += it },
        httpsOnly = false,
        versionOf = { f -> ranVersion += f.name; assertTrue("only a verified, executable download runs", f.canExecute()); says },
    )

    private val idle = SyncActivity(waitingWork = emptySet(), queuedUploads = 0, awaitingExit = emptySet(), heldDeliveries = 0)

    /** Nothing but the installed copy is left in its folder. */
    private fun assertOnlyInstalledCopy() =
        assertEquals(listOf("Tandem.AppImage"), dir.list()!!.sorted())

    @Test fun `a valid signature installs`() = runBlocking {
        publish()
        val u = updater()
        assertEquals(CheckResult.Updating("0.2.1"), u.check(force = true))
        assertTrue(u.wantsInstall())
        assertNull(u.installIfIdle { idle })
        assertEquals(1, applied.size)
        assertArrayEquals(newBytes, installer.installed.readBytes())
        assertTrue(PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(installer.installed.toPath()))
        assertEquals("rwxr-xr-x", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(installer.installed.toPath())))
        assertOnlyInstalledCopy()
    }

    @Test fun `a bad signature is refused and nothing is replaced`() = runBlocking {
        publish(sig = sign(newBytes, with = otherKeys))
        val u = updater()
        u.check(force = true)
        assertFalse(u.wantsInstall())
        assertNull(u.installIfIdle { idle })
        assertTrue(applied.isEmpty())
        assertEquals("old appimage", installer.installed.readText())
        assertOnlyInstalledCopy()   // the download is deleted
        assertEquals(UpdateNoteText("0.2.1 wasn't installed: its signature doesn't match", failed = true), u.note.value?.let { UpdateNoteText(it.text, it.failed) })
        assertTrue(logs.toString(), logs.any { "signature doesn't match" in it })
    }

    @Test fun `a tampered download is refused even with a signature for the real one`() = runBlocking {
        val tampered = newBytes.copyOf().also { it[1000] = (it[1000] + 1).toByte() }
        publish(bytes = tampered, sig = sign(newBytes))
        val u = updater()
        u.check(force = true)
        assertFalse(u.wantsInstall())
        assertEquals("old appimage", installer.installed.readText())
        assertOnlyInstalledCopy()
    }

    @Test fun `a missing sig asset is refused`() = runBlocking {
        publish(sig = null)
        val u = updater()
        val r = u.check(force = true)
        assertEquals(CheckResult.Failed("the release has no Tandem-x86_64.AppImage.sig"), r)
        assertFalse(u.wantsInstall())
        assertTrue(applied.isEmpty())
        assertEquals("old appimage", installer.installed.readText())
        assertOnlyInstalledCopy()
        // Nothing was downloaded at all.
        assertFalse(server.requestCount.let { n -> (0 until n).map { server.takeRequest().url.encodedPath } }.contains("/dl/Tandem-x86_64.AppImage"))
    }

    @Test fun `a signature that isn't 64 bytes is refused`() = runBlocking {
        publish(sig = ByteArray(10))
        val u = updater()
        u.check(force = true)
        assertFalse(u.wantsInstall())
        assertEquals("old appimage", installer.installed.readText())
        assertOnlyInstalledCopy()
    }

    @Test fun `waits while sync is busy`() = runBlocking {
        publish()
        val u = updater()
        u.check(force = true)
        assertEquals("a scan is queued", u.installIfIdle { idle.copy(waitingWork = setOf(SyncWork.FullScan)) })
        assertEquals("2 uploads are waiting", u.installIfIdle { idle.copy(queuedUploads = 2) })
        assertTrue(applied.isEmpty())
        assertEquals("old appimage", installer.installed.readText())
        assertEquals("0.2.1 installs once sync is idle (2 uploads are waiting)", u.note.value?.text)
        assertTrue(u.wantsInstall())
        // Idle again: it goes in.
        assertNull(u.installIfIdle { idle })
        assertArrayEquals(newBytes, installer.installed.readBytes())
    }

    @Test fun `never downgrades`() = runBlocking {
        publish(tag = "v0.1.9")
        val u = updater("0.2.0")
        assertEquals(CheckResult.UpToDate("0.2.0"), u.check(force = true))
        assertFalse(u.wantsInstall())
        publish(tag = "v0.2.0")
        assertEquals(CheckResult.UpToDate("0.2.0"), u.check(force = true))
        assertFalse(u.wantsInstall())
        assertEquals("old appimage", installer.installed.readText())
        assertOnlyInstalledCopy()
    }

    @Test fun `prereleases are not updates`() = runBlocking {
        publish()
        routes["/repos/o/r/releases/latest"] = { ok(releaseJson("v0.3.0", prerelease = true).toByteArray()) }
        val r = updater().check(force = true)
        assertEquals(CheckResult.Failed("the latest release is a draft or a prerelease"), r)
        assertEquals("old appimage", installer.installed.readText())
    }

    @Test fun `automatic installs off only installs what was asked for`() = runBlocking {
        publish()
        auto = false
        val u = updater()
        // The scheduled check does nothing while updates are off.
        assertEquals(CheckResult.Skipped, u.check())
        assertEquals(0, server.requestCount)
        // Check now asks, and installs.
        var first: CheckResult? = null
        val r = u.check(force = true, userAsked = true) { first = it }
        assertEquals(CheckResult.Updating("0.2.1"), first)
        assertEquals(CheckResult.Updating("0.2.1"), r)
        assertTrue(u.wantsInstall())
        assertNull(u.installIfIdle { idle })
        assertArrayEquals(newBytes, installer.installed.readBytes())
    }

    @Test fun `a download made while installs were on waits once they are turned off`() = runBlocking {
        publish()
        val u = updater()
        u.check(force = true)
        auto = false
        assertFalse(u.wantsInstall())
        assertNull(u.installIfIdle { idle })
        assertTrue(applied.isEmpty())
        // Check now finds it downloaded already and installs it.
        assertEquals(CheckResult.Updating("0.2.1"), u.check(force = true, userAsked = true))
        assertTrue(u.wantsInstall())
    }

    @Test fun `check results read as the settings row says them`() {
        assertEquals("Up to date (0.2.0)", CheckResult.UpToDate("0.2.0").text)
        assertEquals("Updating to 0.2.1…", CheckResult.Updating("0.2.1").text)
        assertEquals("Couldn't check: GitHub can't be reached", CheckResult.Failed("GitHub can't be reached").text)
    }

    @Test fun `github unreachable or empty says why`() = runBlocking {
        val u = updater()
        assertEquals(CheckResult.Failed("no release is published yet"), u.check(force = true))
        assertTrue(u.note.value!!.failed)
    }

    @Test fun `a development build never updates itself`() = runBlocking {
        publish()
        val u = updater("0.1.0-dev")
        assertEquals(CheckResult.Failed("this is a development build, which doesn't update itself"), u.check(force = true, userAsked = true))
        assertEquals(0, server.requestCount)
    }

    @Test fun `a failed install is shown and not retried on its own`() = runBlocking {
        publish()
        val u = DesktopUpdater(repo = "o/r", publicKey = keys.public, store = UpdateStore(File(paths.state, "update.json")), dir = dir,
            appVersion = "0.2.0", autoUpdate = { true }, apply = { throw java.io.IOException("disk full") },
            latestUrl = server.url("/repos/o/r/releases/latest").toString(), log = { logs += it }, httpsOnly = false, versionOf = { "0.2.1" })
        u.check(force = true)
        assertNull(u.installIfIdle { idle })
        assertEquals("Couldn't install 0.2.1: disk full", u.note.value?.text)
        assertFalse(u.wantsInstall())
        assertEquals("old appimage", installer.installed.readText())
    }

    @Test fun `a download changed after its check is not installed`() = runBlocking {
        publish()
        val u = updater()
        u.check(force = true)
        dir.listFiles()!!.single { it.name != "Tandem.AppImage" }.appendBytes(byteArrayOf(1))
        assertNull(u.installIfIdle { idle })
        assertTrue(applied.isEmpty())
        assertEquals("old appimage", installer.installed.readText())
        assertOnlyInstalledCopy()
    }

    @Test fun `a newer build cleans up what an older one left`() = runBlocking {
        publish()
        updater().check(force = true)
        File(dir, ".tandem-update-9.part").writeText("cut short")
        // The update went in and this is the new version starting.
        updater("0.2.1")
        assertOnlyInstalledCopy()
    }

    private data class UpdateNoteText(val text: String, val failed: Boolean)

    @Test fun `a refused download is never made executable or run`() = runBlocking {
        publish(sig = sign(newBytes, with = otherKeys))
        updater().check(force = true)
        assertTrue(ranVersion.isEmpty())
        assertOnlyInstalledCopy()
    }

    @Test fun `a signed download that says it is another version is refused`() = runBlocking {
        publish()
        says = "0.2.0"
        val u = updater()
        u.check(force = true)
        assertFalse(u.wantsInstall())
        assertEquals("0.2.1 wasn't installed: it says it is 0.2.0", u.note.value?.text)
        assertEquals("old appimage", installer.installed.readText())
        assertOnlyInstalledCopy()
    }

    @Test fun `a signed download that doesn't start is refused`() = runBlocking {
        publish()
        says = null
        val u = updater()
        u.check(force = true)
        assertFalse(u.wantsInstall())
        assertEquals("0.2.1 wasn't installed: it doesn't start", u.note.value?.text)
        assertOnlyInstalledCopy()
    }

    @Test fun `a malformed asset link is a failed check, not a crash`() = runBlocking {
        publish()
        val assets = """
            {"name": "Tandem-x86_64.AppImage", "size": 10, "browser_download_url": "https://a b/x"},
            {"name": "Tandem-x86_64.AppImage.sha256", "size": 90, "browser_download_url": "https://a b/y"},
            {"name": "Tandem-x86_64.AppImage.sig", "size": 64, "browser_download_url": "https://a b/z"}"""
        routes["/repos/o/r/releases/latest"] = { ok(releaseJson("v0.2.1", assets).toByteArray()) }
        val u = DesktopUpdater(repo = "o/r", publicKey = keys.public, store = UpdateStore(File(paths.state, "update.json")), dir = dir,
            appVersion = "0.2.0", autoUpdate = { true }, apply = { applied += it.name },
            latestUrl = server.url("/repos/o/r/releases/latest").toString(), log = { logs += it }, versionOf = { "0.2.1" })
        var first: CheckResult? = null
        u.check(force = true) { first = it }
        assertEquals(CheckResult.Updating("0.2.1"), first)
        assertEquals("Couldn't download 0.2.1: the release has a link that can't be used", u.note.value?.text)
        assertOnlyInstalledCopy()
    }

    @Test fun `an unexpected error in a check is reported, not thrown`() = runBlocking {
        publish()
        val u = DesktopUpdater(repo = "o/r", publicKey = keys.public, store = UpdateStore(File(paths.state, "update.json")), dir = dir,
            appVersion = "0.2.0", autoUpdate = { true }, apply = { applied += it.name },
            latestUrl = server.url("/repos/o/r/releases/latest").toString(), log = { logs += it }, httpsOnly = false,
            versionOf = { throw IllegalStateException("boom") })
        var first: CheckResult? = null
        val r = u.check(force = true) { first = it }
        assertEquals(CheckResult.Updating("0.2.1"), first)
        assertEquals(CheckResult.Failed("boom"), r)
        assertTrue(u.note.value!!.failed)
        assertOnlyInstalledCopy()
    }

    @Test fun `under the unit the update exits non-zero for systemd`() = runBlocking {
        publish()
        val exits = CopyOnWriteArrayList<Int>()
        val underUnit = Installer(home, null, run = { 0 }, paths = paths, spawn = {}, versionOf = { null },
            env = emptyMap(), selfCgroup = { "0::/user.slice/user-1000.slice/user@1000.service/app.slice/tandem.service\n" })
        File(home, ".config/systemd/user/tandem.service").apply { parentFile.mkdirs(); writeText("[Unit]\n") }
        val u = DesktopUpdater(repo = "o/r", publicKey = keys.public, store = UpdateStore(File(paths.state, "update.json")), dir = dir,
            appVersion = "0.2.0", autoUpdate = { true },
            apply = { f -> installAndRestart(underUnit, paths.runtime, f, { logs += it }, exit = { exits += it }) },
            latestUrl = server.url("/repos/o/r/releases/latest").toString(), log = { logs += it }, httpsOnly = false, versionOf = { "0.2.1" })
        u.check(force = true)
        assertNull(u.installIfIdle { idle })
        assertEquals(listOf(75), exits)
        assertArrayEquals(newBytes, installer.installed.readBytes())
    }

    @Test fun `an update that can't restart keeps the service running and says so`() = runBlocking {
        publish()
        val exits = CopyOnWriteArrayList<Int>()
        // No unit, and no starter can run.
        val stuck = Installer(home, null, run = { 0 }, paths = paths, spawn = { throw java.io.IOException("no /bin/sh") }, versionOf = { null },
            env = emptyMap(), selfCgroup = { null })
        val u = DesktopUpdater(repo = "o/r", publicKey = keys.public, store = UpdateStore(File(paths.state, "update.json")), dir = dir,
            appVersion = "0.2.0", autoUpdate = { true },
            apply = { f -> installAndRestart(stuck, paths.runtime, f, { logs += it }, exit = { exits += it }) },
            latestUrl = server.url("/repos/o/r/releases/latest").toString(), log = { logs += it }, httpsOnly = false, versionOf = { "0.2.1" })
        u.check(force = true)
        assertNull(u.installIfIdle { idle })
        assertTrue(exits.isEmpty())
        assertEquals(UpdateNoteText("Couldn't restart onto 0.2.1: the new service couldn't be started (no /bin/sh)", failed = true),
            u.note.value?.let { UpdateNoteText(it.text, it.failed) })
        assertFalse(u.wantsInstall())
    }

    /** An updater whose install is in place but can't restart; returns it and how many AppImage downloads were served. */
    private fun restartFails(): Pair<() -> DesktopUpdater, java.util.concurrent.atomic.AtomicInteger> {
        val downloads = java.util.concurrent.atomic.AtomicInteger()
        val serve = routes.getValue("/dl/Tandem-x86_64.AppImage")
        routes["/dl/Tandem-x86_64.AppImage"] = { downloads.incrementAndGet(); serve() }
        val make = {
            DesktopUpdater(repo = "o/r", publicKey = keys.public, store = UpdateStore(File(paths.state, "update.json")), dir = dir,
                appVersion = "0.2.0", autoUpdate = { true }, apply = { throw RestartFailed("no /bin/sh") },
                latestUrl = server.url("/repos/o/r/releases/latest").toString(), log = { logs += it }, httpsOnly = false,
                versionOf = { says })
        }
        return make to downloads
    }

    @Test fun `a version that failed to restart isn't downloaded again until Check now`() = runBlocking {
        publish()
        val (make, downloads) = restartFails()
        val u = make()
        u.check(force = true)
        assertNull(u.installIfIdle { idle })
        val failure = "Couldn't restart onto 0.2.1: no /bin/sh"
        assertEquals(failure, u.note.value?.text)
        assertEquals(1, downloads.get())
        // Due checks, in this process and after a restart of the (old) service: no download, the note stays.
        u.check(force = true)
        val again = make()
        again.check(force = true)
        assertEquals(1, downloads.get())
        assertEquals(failure, u.note.value?.text)
        assertEquals(failure, again.note.value?.text)
        assertFalse(again.wantsInstall())
        // Check now tries it again.
        again.check(force = true, userAsked = true)
        assertEquals(2, downloads.get())
        assertTrue(again.wantsInstall())
    }

    @Test fun `a newer version after a failed restart is downloaded`() = runBlocking {
        publish()
        val (make, downloads) = restartFails()
        val u = make()
        u.check(force = true)
        assertNull(u.installIfIdle { idle })
        publish(tag = "v0.2.2")
        says = "0.2.2"
        val (_, newer) = restartFails()
        assertEquals(CheckResult.Updating("0.2.2"), u.check(force = true))
        assertEquals(1, newer.get())
        assertTrue(u.wantsInstall())
        assertEquals(1, downloads.get())
    }
}
