package com.phoneuse.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdateChecker.isNewerVersion("v0.2.0", "0.1.0-voice"))
        assertTrue(AppUpdateChecker.isNewerVersion("1.0.0", "0.9.9"))
        assertFalse(AppUpdateChecker.isNewerVersion("v0.1.0", "0.1.0-voice"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.0.9", "0.1.0"))
    }

    @Test
    fun parsesReleaseAssetApkUrl() {
        val raw = """
            {
              "tag_name": "v0.2.0",
              "name": "Luimas v0.2.0",
              "html_url": "https://github.com/RosendoGaylord/Openphoneuse/releases/tag/v0.2.0",
              "body": "- Added CrossScriptMatcher\n- Added AppUpdateChecker\nSHA-256: abcdef",
              "assets": [
                {"name": "notes.txt", "browser_download_url": "https://github.com/x/notes.txt"},
                {"name": "Luimas-v0.2.0.apk", "browser_download_url": "https://github.com/RosendoGaylord/Openphoneuse/releases/download/v0.2.0/Luimas-v0.2.0.apk"}
              ]
            }
        """.trimIndent()
        val info = AppUpdateChecker.parseReleaseJson(raw, currentVersion = "0.1.0-voice")
        assertNotNull(info)
        assertEquals("0.2.0", info?.versionName)
        assertTrue(info?.downloadUrl?.endsWith(".apk") == true)
        assertFalse(info?.summary?.contains("SHA-256") == true)
    }

    @Test
    fun returnsNullWhenNotNewer() {
        val raw = """{"tag_name": "v0.1.0", "name": "Same"}"""
        assertNull(AppUpdateChecker.parseReleaseJson(raw, currentVersion = "0.1.0-voice"))
    }
}
