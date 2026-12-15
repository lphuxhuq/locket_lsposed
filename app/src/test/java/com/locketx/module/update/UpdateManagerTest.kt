package com.locketx.module.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManagerTest {

    @Test
    fun comparesDottedVersions() {
        assertTrue(UpdateManager.isNewer("1.4.2", "1.4.1"))
        assertTrue(UpdateManager.isNewer("v1.5.0", "1.4.9"))
        assertTrue(UpdateManager.isNewer("1.4.10", "1.4.9"))
        assertTrue(UpdateManager.isNewer("2.0.0", "1.99.99"))
        assertFalse(UpdateManager.isNewer("1.4.1", "1.4.1"))
        assertFalse(UpdateManager.isNewer("1.4.0", "1.4.1"))
        assertFalse(UpdateManager.isNewer("1.4", "1.4.0"))
    }

    @Test
    fun picksTheFirstApkAsset() {
        val release = UpdateManager.parseRelease(
            """
            {
              "tag_name": "v1.4.2",
              "assets": [
                {"name": "sha256.txt", "browser_download_url": "https://example.invalid/sha"},
                {"name": "lsposed_locket_gold.apk", "browser_download_url": "https://example.invalid/apk"}
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(release)
        assertEquals("v1.4.2", release!!.tag)
        assertEquals("1.4.2", release.version)
        assertEquals("lsposed_locket_gold.apk", release.apkName)
        assertEquals("https://example.invalid/apk", release.apkUrl)
    }

    @Test
    fun rejectsAReleaseWithoutAnApkAsset() {
        val release = UpdateManager.parseRelease(
            """{"tag_name":"v1.4.2","assets":[{"name":"notes.md","browser_download_url":"https://example.invalid/n"}]}""",
        )
        assertNull(release)
    }
}
