package com.aniob.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AniobUpdateCheckerTest {

    private val validSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun isVersionNewerComparesSemanticVersions() {
        assertTrue(AniobUpdateChecker.isVersionNewer("v1.0.9", "1.0.8"))
        assertTrue(AniobUpdateChecker.isVersionNewer("1.1.0", "1.0.9"))
        assertTrue(AniobUpdateChecker.isVersionNewer("v2.0.0", "1.9.9"))
        assertFalse(AniobUpdateChecker.isVersionNewer("v1.0.8", "1.0.8"))
        assertFalse(AniobUpdateChecker.isVersionNewer("v1.0.7", "1.0.8"))
        assertFalse(AniobUpdateChecker.isVersionNewer("v1.0.8-beta.1", "1.0.8"))
    }

    @Test
    fun parseLatestReleaseJsonSelectsSignedReleaseApkAndChecksum() {
        val json = """
            {
              "tag_name": "v1.0.9",
              "html_url": "https://github.com/RevanthBoina/Aniob/releases/tag/v1.0.9",
              "body": "Bug fixes and faster updates.",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "app-release-unsigned.apk",
                  "browser_download_url": "https://github.com/RevanthBoina/Aniob/releases/download/v1.0.9/app-release-unsigned.apk",
                  "size": 1000
                },
                {
                  "name": "app-release.apk",
                  "browser_download_url": "https://github.com/RevanthBoina/Aniob/releases/download/v1.0.9/app-release.apk",
                  "size": 25000000,
                  "digest": "sha256:$validSha"
                },
                {
                  "name": "checksums.txt",
                  "browser_download_url": "https://github.com/RevanthBoina/Aniob/releases/download/v1.0.9/checksums.txt"
                }
              ]
            }
        """.trimIndent()

        val info = AniobUpdateChecker.parseLatestReleaseJson(json, "1.0.8")
        assertTrue(info.isUpdateAvailable)
        assertTrue(info.canInstallInApp)
        assertEquals("v1.0.9", info.latestVersion)
        assertEquals("app-release.apk", info.apkFileName)
        assertEquals(25_000_000L, info.apkSizeBytes)
        assertEquals(validSha, info.expectedSha256)
        assertEquals(
            "https://github.com/RevanthBoina/Aniob/releases/download/v1.0.9/checksums.txt",
            info.checksumUrl
        )
        assertEquals("Bug fixes and faster updates.", info.releaseNotes)
    }

    @Test
    fun parseLatestReleaseJsonRejectsUntrustedDownloadUrls() {
        val json = """
            {
              "tag_name": "v1.0.9",
              "html_url": "https://evil.example/releases/v1.0.9",
              "assets": [
                {
                  "name": "app-release.apk",
                  "browser_download_url": "https://evil.example/app-release.apk"
                },
                {
                  "name": "checksums.txt",
                  "browser_download_url": "http://github.com/RevanthBoina/Aniob/releases/download/v1.0.9/checksums.txt"
                }
              ]
            }
        """.trimIndent()

        val info = AniobUpdateChecker.parseLatestReleaseJson(json, "1.0.8")
        assertTrue(info.isUpdateAvailable)
        assertFalse(info.canInstallInApp)
        assertNull(info.downloadUrl)
        assertNull(info.checksumUrl)
        assertNull(info.releasePageUrl)
    }

    @Test
    fun parseLatestReleaseJsonIgnoresDraftsAndPrereleases() {
        val draft = """{"tag_name":"v9.9.9","draft":true,"assets":[]}"""
        val pre = """{"tag_name":"v9.9.9-rc1","prerelease":true,"assets":[]}"""
        assertFalse(AniobUpdateChecker.parseLatestReleaseJson(draft, "1.0.8").isUpdateAvailable)
        assertFalse(AniobUpdateChecker.parseLatestReleaseJson(pre, "1.0.8").isUpdateAvailable)
    }

    @Test
    fun parseChecksumForFileMatchesSha256SumFormat() {
        val checksums = """
            aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  other.apk
            $validSha *app-release.apk
        """.trimIndent()

        assertEquals(validSha, AniobUpdateChecker.parseChecksumForFile(checksums, "app-release.apk"))
        assertNull(AniobUpdateChecker.parseChecksumForFile(checksums, "missing.apk"))
    }

    @Test
    fun isAllowedDownloadUrlRequiresHttpsAndGitHubHosts() {
        assertTrue(
            AniobUpdateChecker.isAllowedDownloadUrl(
                "https://github.com/RevanthBoina/Aniob/releases/download/v1.0.9/app-release.apk"
            )
        )
        assertTrue(
            AniobUpdateChecker.isAllowedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/123/app.apk"
            )
        )
        assertTrue(
            AniobUpdateChecker.isAllowedDownloadUrl(
                "https://release-assets.githubusercontent.com/123/app.apk"
            )
        )
        assertFalse(AniobUpdateChecker.isAllowedDownloadUrl("http://github.com/foo/bar.apk"))
        assertFalse(AniobUpdateChecker.isAllowedDownloadUrl("https://evil.example/bar.apk"))
        assertFalse(AniobUpdateChecker.isAllowedDownloadUrl("https://user:pass@github.com/foo/bar.apk"))
    }

    @Test
    fun sanitizeApkFileNameRemovesTraversalAndUnsafeCharacters() {
        assertEquals("app-release.apk", AniobUpdateChecker.sanitizeApkFileName("../../app-release.apk"))
        assertEquals("my_update.apk", AniobUpdateChecker.sanitizeApkFileName("my update"))
    }
}
