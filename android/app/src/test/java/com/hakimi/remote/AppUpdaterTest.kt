package com.hakimi.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun normalizeRepoHandlesUrlsAndValidatesFormat() {
        assertEquals("cli117/hakimi-remote", AppUpdater.normalizeRepo("cli117/hakimi-remote"))
        assertEquals("cli117/hakimi-remote", AppUpdater.normalizeRepo("https://github.com/cli117/hakimi-remote.git"))
        assertEquals("cli117/hakimi-remote", AppUpdater.normalizeRepo("https://github.com/cli117/hakimi-remote/"))

        var threw = false
        try {
            AppUpdater.normalizeRepo("not-a-valid-repo")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun allowedDownloadUrlRestrictsToHttpsGitHubHosts() {
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://github.com/cli117/hakimi-remote/releases/download/v1.2.0/hakimi-remote-v1.2.0.apk"))
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123"))
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://release-assets.githubusercontent.com/some/file.apk"))

        assertFalse(AppUpdater.isAllowedDownloadUrl("http://github.com/cli117/hakimi-remote/releases/download/v1.2.0/a.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("https://evil.example.com/hakimi.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("https://github.com.evil.com/hakimi.apk"))
    }

    @Test
    fun versionComparisonHandlesSemverAndVersionCode() {
        assertTrue(AppUpdater.isNewerVersion("1.2.0", 3, "1.1.0", 2))
        assertTrue(AppUpdater.isNewerVersion("v2.0.0", 0, "1.9.9", 50))
        assertTrue(AppUpdater.isNewerVersion("1.2.1", 0, "1.2.0", 3))
        assertTrue(AppUpdater.isNewerVersion("1.2.0", 4, "1.2.0", 3))

        assertFalse(AppUpdater.isNewerVersion("1.2.0", 3, "1.2.0", 3))
        assertFalse(AppUpdater.isNewerVersion("1.1.9", 99, "1.2.0", 3))
        assertFalse(AppUpdater.isNewerVersion("1.2.0", 2, "1.2.0", 3))
    }

    @Test
    fun extractTagFromRedirectParsesGitHubReleaseLocation() {
        assertEquals(
            "v1.3.0",
            AppUpdater.extractTagFromLatestRedirect("https://github.com/cli117/hakimi-remote/releases/tag/v1.3.0")
        )
        assertNull(
            AppUpdater.extractTagFromLatestRedirect("https://github.com/cli117/hakimi-remote/releases")
        )
    }

    @Test
    fun parseLatestJsonParsesValidManifestAndRejectsBadHostOrHash() {
        val validHash = "a".repeat(64)
        val raw = """
            {
              "versionName": "1.3.0",
              "versionCode": 4,
              "tagName": "v1.3.0",
              "apkUrl": "https://github.com/cli117/hakimi-remote/releases/download/v1.3.0/hakimi-remote-v1.3.0.apk",
              "sha256": "$validHash",
              "notes": "修复若干问题"
            }
        """.trimIndent()
        val info = AppUpdater.parseLatestJson("cli117/hakimi-remote", raw)
        assertEquals("1.3.0", info.versionName)
        assertEquals(4, info.versionCode)
        assertEquals("v1.3.0", info.tagName)
        assertEquals(validHash, info.sha256)
        assertEquals("修复若干问题", info.notes)

        var badUrlThrew = false
        try {
            AppUpdater.parseLatestJson(
                "cli117/hakimi-remote",
                """{"versionName":"1.3.0","apkUrl":"https://evil.com/a.apk"}"""
            )
        } catch (_: IllegalArgumentException) {
            badUrlThrew = true
        }
        assertTrue(badUrlThrew)

        var badHashThrew = false
        try {
            AppUpdater.parseLatestJson(
                "cli117/hakimi-remote",
                """{"versionName":"1.3.0","sha256":"not-a-sha256"}"""
            )
        } catch (_: IllegalArgumentException) {
            badHashThrew = true
        }
        assertTrue(badHashThrew)
    }
}
