package com.ytaudio.offline.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkSelfUpdaterTest {

    @Test
    fun `parseReleaseTag parses android semver and run number and ignores non-android tags`() {
        val parsed = ApkSelfUpdater.parseReleaseTag("android-v3.5.0-20")
        assertNotNull(parsed)
        assertEquals("3.5.0", parsed!!.version)
        assertEquals(20, parsed.runNumber)

        val noRun = ApkSelfUpdater.parseReleaseTag("android-v3.6.1")
        assertNotNull(noRun)
        assertEquals("3.6.1", noRun!!.version)
        assertEquals(0, noRun.runNumber)

        assertNull(ApkSelfUpdater.parseReleaseTag("ios-v3.5.0-20"))
        assertNull(ApkSelfUpdater.parseReleaseTag("v3.5.0"))
        assertNull(ApkSelfUpdater.parseReleaseTag("ui-ota-3.5.0"))
        assertNull(ApkSelfUpdater.parseReleaseTag("android-v3.5-bad"))
    }

    @Test
    fun `isNewerRelease compares semver and ci run number against versionCode accurately`() {
        val v350Run20 = ApkSelfUpdater.parseReleaseTag("android-v3.5.0-20")!!

        // Higher semver always wins regardless of old versionCode
        assertTrue(ApkSelfUpdater.isNewerRelease(v350Run20, currentVersion = "3.4.0", currentVersionCode = 99))

        // Same semver compares runNumber against (versionCode - VERSION_CODE_BASE)
        assertTrue(
            ApkSelfUpdater.isNewerRelease(
                v350Run20,
                currentVersion = "3.5.0",
                currentVersionCode = ApkSelfUpdater.VERSION_CODE_BASE
            )
        )
        assertTrue(
            ApkSelfUpdater.isNewerRelease(
                v350Run20,
                currentVersion = "3.5.0",
                currentVersionCode = ApkSelfUpdater.VERSION_CODE_BASE + 19
            )
        )
        assertFalse(
            ApkSelfUpdater.isNewerRelease(
                v350Run20,
                currentVersion = "3.5.0",
                currentVersionCode = ApkSelfUpdater.VERSION_CODE_BASE + 20
            )
        )
        assertFalse(
            ApkSelfUpdater.isNewerRelease(
                v350Run20,
                currentVersion = "3.5.0",
                currentVersionCode = ApkSelfUpdater.VERSION_CODE_BASE + 25
            )
        )

        // Lower semver is rejected even with a huge runNumber
        val v340Run999 = ApkSelfUpdater.parseReleaseTag("android-v3.4.0-999")!!
        assertFalse(
            ApkSelfUpdater.isNewerRelease(
                v340Run999,
                currentVersion = "3.5.0",
                currentVersionCode = ApkSelfUpdater.VERSION_CODE_BASE
            )
        )
    }

    @Test
    fun `isAllowedApkDownloadUrl enforces HTTPS GitHub host allowlist strictly`() {
        assertTrue(ApkSelfUpdater.isAllowedApkDownloadUrl("https://github.com/CongDjnhh/109-hz/releases/download/android-v3.5.0-20/app-release.apk"))
        assertTrue(ApkSelfUpdater.isAllowedApkDownloadUrl("https://api.github.com/repos/CongDjnhh/109-hz/releases?per_page=10"))
        assertTrue(ApkSelfUpdater.isAllowedApkDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset-123/app.apk"))
        assertTrue(ApkSelfUpdater.isAllowedApkDownloadUrl("https://release-assets.githubusercontent.com/github-production-release-asset-123/app.apk"))

        // Reject HTTP cleartext
        assertFalse(ApkSelfUpdater.isAllowedApkDownloadUrl("http://github.com/CongDjnhh/109-hz/releases/download/android-v3.5.0-20/app-release.apk"))
        assertFalse(ApkSelfUpdater.isAllowedApkDownloadUrl("http://objects.githubusercontent.com/app.apk"))

        // Reject non-GitHub hosts, spoofing subdomains, and userinfo tricks
        assertFalse(ApkSelfUpdater.isAllowedApkDownloadUrl("https://evil.com/app-release.apk"))
        assertFalse(ApkSelfUpdater.isAllowedApkDownloadUrl("https://github.com.evil.com/app-release.apk"))
        assertFalse(ApkSelfUpdater.isAllowedApkDownloadUrl("https://github.com@evil.com/app-release.apk"))
        assertFalse(ApkSelfUpdater.isAllowedApkDownloadUrl("file:///sdcard/app-release.apk"))
        assertFalse(ApkSelfUpdater.isAllowedApkDownloadUrl(""))
    }

    @Test
    fun `parseLatestApkRelease selects highest valid Android APK release and skips drafts or untrusted assets`() {
        val json = """
            [
              {
                "tag_name": "ios-v3.6.0-30",
                "draft": false,
                "prerelease": false,
                "body": "iOS release",
                "assets": [
                  { "name": "109Hz.ipa", "size": 5000000, "browser_download_url": "https://github.com/CongDjnhh/109-hz/releases/download/ios-v3.6.0-30/109Hz.ipa" }
                ]
              },
              {
                "tag_name": "android-v3.6.0-99",
                "draft": true,
                "prerelease": false,
                "body": "Draft release",
                "assets": [
                  { "name": "app-release.apk", "size": 15000000, "browser_download_url": "https://github.com/CongDjnhh/109-hz/releases/download/android-v3.6.0-99/app-release.apk" }
                ]
              },
              {
                "tag_name": "android-v3.5.1-22",
                "draft": false,
                "prerelease": false,
                "body": "Untrusted host",
                "assets": [
                  { "name": "app-release.apk", "size": 15000000, "browser_download_url": "https://evil.example/app-release.apk" }
                ]
              },
              {
                "tag_name": "android-v3.5.0-20",
                "draft": false,
                "prerelease": false,
                "body": "Luxury icon + true crossfade",
                "assets": [
                  { "name": "app-release.apk", "size": 18000000, "browser_download_url": "https://github.com/CongDjnhh/109-hz/releases/download/android-v3.5.0-20/app-release.apk" }
                ]
              }
            ]
        """.trimIndent()

        val found = ApkSelfUpdater.parseLatestApkRelease(
            releasesJson = json,
            currentVersion = "3.4.0",
            currentVersionCode = 10
        )
        assertNotNull(found)
        assertEquals("3.5.0", found!!.version)
        assertEquals("android-v3.5.0-20", found.tagName)
        assertEquals(20, found.runNumber)
        assertEquals("Luxury icon + true crossfade", found.releaseNotes)

        val upToDate = ApkSelfUpdater.parseLatestApkRelease(
            releasesJson = json,
            currentVersion = "3.5.0",
            currentVersionCode = ApkSelfUpdater.VERSION_CODE_BASE + 20
        )
        assertNull(upToDate)
    }

    @Test
    fun `AppUpdateState toJson includes all required fields`() {
        val json = AppUpdateState(
            availableVersion = "3.5.0",
            availableTag = "android-v3.5.0-20",
            downloadUrl = "https://github.com/CongDjnhh/109-hz/releases/download/android-v3.5.0-20/app-release.apk",
            releaseNotes = "New features",
            isChecking = false,
            isDownloading = true,
            downloadProgress = 42,
            status = "Downloading 42%"
        ).toJson()

        assertEquals("3.5.0", json.getString("availableVersion"))
        assertEquals("android-v3.5.0-20", json.getString("availableTag"))
        assertEquals(42, json.getInt("downloadProgress"))
        assertTrue(json.getBoolean("isDownloading"))
        assertFalse(json.getBoolean("isChecking"))
        assertEquals("Downloading 42%", json.getString("status"))
    }
}
