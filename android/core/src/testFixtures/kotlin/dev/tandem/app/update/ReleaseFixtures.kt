package dev.tandem.app.update

const val RELEASE_APK_URL = "https://github.com/YoruDev-Ryland/Tandem/releases/download/v0.3.0/tandem.apk"
const val RELEASE_SHA_URL = "https://github.com/YoruDev-Ryland/Tandem/releases/download/v0.3.0/tandem.apk.sha256"

/** A release as GitHub's /releases/latest returns it, trimmed to the fields that matter plus a few that don't. */
fun releaseJson(
    tag: String = "v0.3.0",
    assets: String = """
        {"name": "tandem.apk", "size": 12345678, "browser_download_url": "$RELEASE_APK_URL", "content_type": "application/vnd.android.package-archive"},
        {"name": "tandem.apk.sha256", "size": 77, "browser_download_url": "$RELEASE_SHA_URL"}
    """,
    draft: Boolean = false,
    prerelease: Boolean = false,
) = """{"url": "https://api.github.com/repos/x/y/releases/1", "id": 1, "tag_name": "$tag", "name": "Tandem $tag",
    "draft": $draft, "prerelease": $prerelease, "published_at": "2026-11-20T10:00:00Z", "assets": [$assets],
    "body": "notes", "author": {"login": "someone"}}"""
