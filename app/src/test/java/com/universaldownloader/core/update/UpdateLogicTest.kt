package com.universaldownloader.core.update

import com.universaldownloader.core.model.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.1.0 — pure self-update logic (fixture JSON only, no network). */
class UpdateLogicTest {

    private fun v(s: String) = AppVersion.parse(s)!!

    private fun releaseJson(
        tag: String = "v1.1.1",
        draft: Boolean = false,
        prerelease: Boolean = false,
        assets: String = """[
          {"name":"test-results.zip","size":10,"browser_download_url":"https://github.com/Michaeldcs/universal-downloader/releases/download/v1.1.1/test-results.zip"},
          {"name":"UniversalDownloader-v1.1.1.apk","size":123456789,"browser_download_url":"https://github.com/Michaeldcs/universal-downloader/releases/download/v1.1.1/UniversalDownloader-v1.1.1.apk"}
        ]"""
    ) = """{
      "url": "https://api.github.com/repos/Michaeldcs/universal-downloader/releases/1",
      "tag_name": "$tag", "name": "Universal Downloader $tag \"final\" é",
      "draft": $draft, "prerelease": $prerelease, "author": {"login": "Michaeldcs", "id": 1},
      "body": "Notas:\n- item", "assets": $assets, "extra": [1, 2.5, -3e2, true, null, {}, []]
    }"""

    @Test
    fun versionsCompareNumericallyNotAsStrings() {
        assertTrue(v("1.1.0") > v("1.0.11"))
        assertTrue(v("1.0.11") > v("1.0.9"))
        assertTrue(v("v1.10.0") > v("1.9.9"))
        assertTrue(v("2.0") > v("1.99.99"))
        assertEquals(0, v("1.1").compareTo(v("1.1.0")))
        assertEquals(0, v("v1.1.0").compareTo(v("1.1.0")))
        assertTrue("release beats its pre-release", v("1.1.0") > v("1.1.0-beta.1"))
        assertTrue(v("1.1.0-beta.2") > v("1.1.0-beta.1"))
        listOf(null, "", "latest", "1..0", "v", "1.a.0").forEach { assertNull(it, AppVersion.parse(it)) }
        assertEquals("1.1.0", v("v1.1.0").toString())
    }

    @Test
    fun parsesTagAndPicksTheApkAsset() {
        val r = ReleaseParser.parse(releaseJson())!!
        assertEquals("v1.1.1", r.tag)
        assertEquals(v("1.1.1"), r.version)
        assertEquals("UniversalDownloader-v1.1.1.apk", r.apkName)
        assertEquals("https://github.com/Michaeldcs/universal-downloader/releases/download/v1.1.1/UniversalDownloader-v1.1.1.apk", r.apkUrl)
        assertEquals(123456789L, r.apkSize)
    }

    @Test
    fun rejectsDraftsPreReleasesBadTagsAndMissingOrForeignApks() {
        assertNull(ReleaseParser.parse(releaseJson(draft = true)))
        assertNull(ReleaseParser.parse(releaseJson(prerelease = true)))
        assertNull(ReleaseParser.parse(releaseJson(tag = "nightly")))
        assertNull(ReleaseParser.parse(releaseJson(assets = "[]")))
        assertNull("APK from another host", ReleaseParser.parse(releaseJson(assets =
            """[{"name":"UniversalDownloader.apk","size":1,"browser_download_url":"https://evil.example/UniversalDownloader.apk"}]""")))
        assertNull("APK from another repo", ReleaseParser.parse(releaseJson(assets =
            """[{"name":"UniversalDownloader.apk","size":1,"browser_download_url":"https://github.com/someone/else/releases/download/v1/UniversalDownloader.apk"}]""")))
        assertNull("plain http", ReleaseParser.parse(releaseJson(assets =
            """[{"name":"a.apk","size":1,"browser_download_url":"http://github.com/Michaeldcs/universal-downloader/releases/download/v1/a.apk"}]""")))
        listOf("", "not json", "{", "[]", "{\"tag_name\": 5}").forEach { assertNull(it, ReleaseParser.parse(it)) }
    }

    @Test
    fun fallsBackToAnyReleaseApkName() {
        val r = ReleaseParser.parse(releaseJson(assets = """[
          {"name":"app-debug.apk","size":1,"browser_download_url":"https://github.com/Michaeldcs/universal-downloader/releases/download/v1.1.1/app-debug.apk"},
          {"name":"app-release.apk","size":2,"browser_download_url":"https://github.com/Michaeldcs/universal-downloader/releases/download/v1.1.1/app-release.apk"}
        ]"""))!!
        assertEquals("app-release.apk", r.apkName)
    }

    @Test
    fun newerOnlyWhenTheReleaseIsGreater() {
        val r = ReleaseParser.parse(releaseJson(tag = "v1.1.0"))!!
        assertTrue(UpdatePolicy.isNewer(r, "1.0.11"))
        assertFalse(UpdatePolicy.isNewer(r, "1.1.0"))
        assertFalse(UpdatePolicy.isNewer(r, "1.2.0"))
        assertFalse("unknown installed version → no update", UpdatePolicy.isNewer(r, null))
    }

    @Test
    fun checksAboutOnceADay() {
        val day = UpdatePolicy.CHECK_INTERVAL_MS
        assertTrue(UpdatePolicy.shouldCheck(0, 1_000))
        assertFalse(UpdatePolicy.shouldCheck(10_000, 10_000 + day - 1))
        assertTrue(UpdatePolicy.shouldCheck(10_000, 10_000 + day))
        assertTrue("clock went backwards", UpdatePolicy.shouldCheck(10_000, 5_000))
        assertTrue(UpdatePolicy.shouldCheck(10_000, 10_001, force = true))
    }

    @Test
    fun installNeverInterruptsADownload() {
        val idle = listOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED, DownloadStatus.PAUSED, DownloadStatus.CANCELLED)
        assertNull(UpdatePolicy.installBlock(idle, false, appVisible = false, apkReady = true))
        assertEquals(UpdatePolicy.Block.ACTIVE_DOWNLOAD,
            UpdatePolicy.installBlock(idle + DownloadStatus.DOWNLOADING, false, false, true))
        assertEquals(UpdatePolicy.Block.ACTIVE_DOWNLOAD,
            UpdatePolicy.installBlock(idle + DownloadStatus.QUEUED, false, false, true))
        assertEquals("quick download being prepared", UpdatePolicy.Block.ACTIVE_DOWNLOAD,
            UpdatePolicy.installBlock(idle, true, false, true))
        // Even a tap on "install" waits while a download runs.
        assertEquals(UpdatePolicy.Block.ACTIVE_DOWNLOAD,
            UpdatePolicy.installBlock(listOf(DownloadStatus.DOWNLOADING), false, true, true, userTappedInstall = true))
        assertEquals(UpdatePolicy.Block.APP_VISIBLE, UpdatePolicy.installBlock(idle, false, true, true))
        assertNull(UpdatePolicy.installBlock(idle, false, true, true, userTappedInstall = true))
        assertEquals(UpdatePolicy.Block.NOTHING_READY, UpdatePolicy.installBlock(idle, false, false, false))
    }

    @Test
    fun downloadCompletenessAndFileName() {
        assertTrue(UpdatePolicy.isCompleteDownload(100, 100))
        assertFalse(UpdatePolicy.isCompleteDownload(99, 100))
        assertFalse(UpdatePolicy.isCompleteDownload(0, 0))
        assertTrue(UpdatePolicy.isCompleteDownload(5, 0))
        assertEquals("UniversalDownloader-v1.1.0.apk", UpdatePolicy.apkFileName(v("v1.1.0")))
        assertEquals("UniversalDownloader-v1.2.0-rc_1.apk", UpdatePolicy.apkFileName(AppVersion(listOf(1, 2, 0), "rc/1")))
    }

    @Test
    fun miniJsonHandlesEscapesNumbersAndNesting() {
        val parsed = MiniJson.parse("""{"a":"x\"y\\z\/é\n","b":[1,-2,3.5,1e3,true,false,null],"c":{"d":{}}}""") as Map<*, *>
        assertEquals("x\"y\\z/é\n", parsed["a"])
        assertEquals(listOf(1L, -2L, 3.5, 1000.0, true, false, null), parsed["b"])
        assertEquals(mapOf("d" to emptyMap<String, Any?>()), parsed["c"])
        listOf("{\"a\":}", "[1,]", "{\"a\" 1}", "\"open", "tru", "{} x").forEach {
            assertTrue(it, runCatching { MiniJson.parse(it) }.isFailure)
        }
    }
}
