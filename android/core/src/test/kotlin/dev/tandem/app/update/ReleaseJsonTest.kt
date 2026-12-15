package dev.tandem.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val APK_URL = RELEASE_APK_URL
private const val SHA_URL = RELEASE_SHA_URL

class ReleaseJsonTest {
    @Test fun aWellFormedReleaseGivesItsVersionAndBothAssets() {
        val r = (parseRelease(releaseJson()) as ReleaseParse.Ok).release
        assertEquals("v0.3.0", r.tag)
        assertEquals("0.3.0", r.versionName)
        assertEquals(3_000, r.versionCode)
        assertEquals(APK_URL, r.apk.url)
        assertEquals(12_345_678L, r.apk.size)
        assertEquals(SHA_URL, r.sha256.url)
    }

    @Test fun otherAssetsAlongsideAreFine() {
        val r = parseRelease(releaseJson(assets = """
            {"name": "server.tar.gz", "size": 1, "browser_download_url": "https://x/server.tar.gz"},
            {"name": "tandem.apk", "size": 10, "browser_download_url": "$APK_URL"},
            {"name": "tandem.apk.sha256", "size": 77, "browser_download_url": "$SHA_URL"}
        """))
        assertTrue(r is ReleaseParse.Ok)
    }

    @Test fun aMissingApkOrChecksumIsNotAnUpdate() {
        val noApk = parseRelease(releaseJson(assets = """{"name": "tandem.apk.sha256", "size": 77, "browser_download_url": "$SHA_URL"}"""))
        assertEquals(ReleaseParse.Invalid("the release has no tandem.apk"), noApk)
        val noSha = parseRelease(releaseJson(assets = """{"name": "tandem.apk", "size": 10, "browser_download_url": "$APK_URL"}"""))
        assertEquals(ReleaseParse.Invalid("the release has no tandem.apk.sha256"), noSha)
        assertEquals(ReleaseParse.Invalid("the release has no tandem.apk"), parseRelease(releaseJson(assets = "")))
    }

    @Test fun wronglyNamedAssetsDoNotCount() {
        val r = parseRelease(releaseJson(assets = """
            {"name": "tandem-v0.3.0.apk", "size": 10, "browser_download_url": "$APK_URL"},
            {"name": "Tandem.APK", "size": 10, "browser_download_url": "$APK_URL"},
            {"name": "tandem.apk.sha256", "size": 77, "browser_download_url": "$SHA_URL"}
        """))
        assertEquals(ReleaseParse.Invalid("the release has no tandem.apk"), r)
    }

    @Test fun anAssetWithoutAUsableLinkOrSizeIsMissing() {
        for (apk in listOf(
            """{"name": "tandem.apk", "size": 10}""",
            """{"name": "tandem.apk", "size": 10, "browser_download_url": ""}""",
            """{"name": "tandem.apk", "size": 10, "browser_download_url": "http://github.com/a/tandem.apk"}""",
            """{"name": "tandem.apk", "size": 0, "browser_download_url": "$APK_URL"}""",
            """{"name": "tandem.apk", "browser_download_url": "$APK_URL"}""",
        )) {
            val r = parseRelease(releaseJson(assets = """$apk, {"name": "tandem.apk.sha256", "size": 77, "browser_download_url": "$SHA_URL"}"""))
            assertEquals(apk, ReleaseParse.Invalid("the release has no tandem.apk"), r)
        }
    }

    @Test fun aTagThatIsNotAVersionIsRefused() {
        assertEquals(ReleaseParse.Invalid("the release tag \"nightly\" is not a version"), parseRelease(releaseJson(tag = "nightly")))
    }

    @Test fun draftsAndPrereleasesAreRefusedEvenIfServed() {
        assertTrue(parseRelease(releaseJson(draft = true)) is ReleaseParse.Invalid)
        assertTrue(parseRelease(releaseJson(prerelease = true)) is ReleaseParse.Invalid)
    }

    @Test fun unreadableJsonIsRefused() {
        assertEquals(ReleaseParse.Invalid("GitHub's answer could not be read"), parseRelease("<html>rate limited</html>"))
        assertEquals(ReleaseParse.Invalid("GitHub's answer could not be read"), parseRelease("""{"message": "Not Found"}"""))
        assertEquals(ReleaseParse.Invalid("GitHub's answer could not be read"), parseRelease("[]"))
    }

    @Test fun theChecksumIsTheFirstTokenOfTheShaFile() {
        val hex = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
        assertEquals(hex, parseSha256(hex))
        assertEquals(hex, parseSha256("$hex  tandem.apk\n"))
        assertEquals(hex, parseSha256("\n  $hex\ttandem.apk"))
        assertEquals(hex, parseSha256(hex.uppercase() + " tandem.apk"))
    }

    @Test fun aChecksumThatIsNotSha256HexIsRefused() {
        assertNull(parseSha256(""))
        assertNull(parseSha256("   "))
        assertNull(parseSha256("abc123 tandem.apk"))
        assertNull(parseSha256("9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a0"))     // 63
        assertNull(parseSha256("9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a0899")) // 66
        assertNull(parseSha256("zf86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"))
    }

    @Test fun otherAssetNamesCanBeAskedForAndEveryUsableAssetIsKept() {
        val r = parseRelease(releaseJson(assets = """
            {"name": "Tandem-x86_64.AppImage", "size": 10, "browser_download_url": "https://x/Tandem-x86_64.AppImage"},
            {"name": "Tandem-x86_64.AppImage.sha256", "size": 90, "browser_download_url": "https://x/Tandem-x86_64.AppImage.sha256"},
            {"name": "Tandem-x86_64.AppImage.sig", "size": 64, "browser_download_url": "https://x/Tandem-x86_64.AppImage.sig"},
            {"name": "plain.sig", "size": 64, "browser_download_url": "http://x/plain.sig"}
        """), asset = "Tandem-x86_64.AppImage", checksum = "Tandem-x86_64.AppImage.sha256")
        val ok = (r as ReleaseParse.Ok).release
        assertEquals("https://x/Tandem-x86_64.AppImage", ok.apk.url)
        assertEquals("https://x/Tandem-x86_64.AppImage.sha256", ok.sha256.url)
        assertEquals(listOf("Tandem-x86_64.AppImage", "Tandem-x86_64.AppImage.sha256", "Tandem-x86_64.AppImage.sig"), ok.assets.map { it.name })
        assertEquals(ReleaseParse.Invalid("the release has no Tandem-x86_64.AppImage"), parseRelease(releaseJson(), asset = "Tandem-x86_64.AppImage"))
    }
}
