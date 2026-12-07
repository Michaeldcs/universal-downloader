package com.universaldownloader.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.0.11 — "Todos" folders by source platform, derived from the stored
 * source link. Fixture links only (no network).
 */
class SourceFoldersTest {

    @Test
    fun knownPlatformsMapToTheirNames() {
        val cases = mapOf(
            "https://www.youtube.com/watch?v=abc" to "YouTube",
            "https://youtu.be/nmhYX5IeJDk" to "YouTube",
            "https://m.youtube.com/shorts/nmhYX5IeJDk" to "YouTube",
            "https://music.youtube.com/watch?v=x" to "YouTube",
            "https://www.facebook.com/watch/?v=1" to "Facebook",
            "https://fb.watch/abc/" to "Facebook",
            "https://m.facebook.com/reel/1" to "Facebook",
            "https://www.instagram.com/reel/abc/" to "Instagram",
            "https://x.com/user/status/1" to "X",
            "https://twitter.com/user/status/1" to "X",
            "https://mobile.twitter.com/user/status/1" to "X",
            "https://www.tiktok.com/@a/video/1" to "TikTok",
            "https://vm.tiktok.com/ZMabc/" to "TikTok",
            "https://www.pinterest.com/pin/1/" to "Pinterest",
            "https://br.pinterest.com/pin/1/" to "Pinterest",
            "https://www.pinterest.com.br/pin/1/" to "Pinterest",
            "https://pinterest.co.uk/pin/1/" to "Pinterest",
            "https://pin.it/abc" to "Pinterest",
            "https://vimeo.com/123" to "Vimeo",
            "https://player.vimeo.com/video/123" to "Vimeo",
            "https://www.dailymotion.com/video/x1" to "Dailymotion",
            "https://www.reddit.com/r/a/comments/1/" to "Reddit",
            "https://video.twimg.com/ext_tw_video/1/vid/720x1280/a.mp4" to "X"
        )
        cases.forEach { (url, name) -> assertEquals(url, name, SourceFolders.folderNameFor(url)) }
    }

    @Test
    fun unknownSitesUseTheirDomainAndOtherwiseOutros() {
        assertEquals("example-video-site.example", SourceFolders.folderNameFor("https://example-video-site.example/watch/123"))
        assertEquals("example.com", SourceFolders.folderNameFor("https://www.example.com/v/1"))
        assertEquals("example.org", SourceFolders.folderNameFor("https://cdn.video.example.org/a.mp4"))
        assertEquals("site.com.br", SourceFolders.folderNameFor("https://videos.site.com.br/x"))
        assertEquals("site.co.uk", SourceFolders.folderNameFor("http://m.site.co.uk/x"))
        // Look-alikes are NOT the platform.
        assertEquals("notyoutube.com", SourceFolders.folderNameFor("https://notyoutube.com/watch"))
        assertEquals("notpinterest.com", SourceFolders.folderNameFor("https://notpinterest.com/pin/1"))
        listOf(
            "https://192.168.0.10/video.mp4", "http://localhost:8080/v.mp4", "https://[::1]/v.mp4",
            "https://intranet/v.mp4", "not a link", "", "ftp://example.com/v.mp4", "file:///sdcard/v.mp4"
        ).forEach { assertEquals(it, SourceFolders.OTHER, SourceFolders.folderNameFor(it)) }
    }

    @Test
    fun lookAlikeHostUnderAnotherDomainIsGroupedByThatDomain() {
        assertEquals("evil.example", SourceFolders.folderNameFor("https://youtube.com.evil.example/x"))
    }

    @Test
    fun groupsOnlyVideosWithCountsNewestFirst() {
        val downloads = listOf(
            item("1", "https://youtu.be/a", DownloadType.VIDEO, createdAt = 100),
            item("2", "https://www.youtube.com/watch?v=b", DownloadType.VIDEO, createdAt = 300),
            item("3", "https://x.com/u/status/1", DownloadType.VIDEO, createdAt = 200),
            item("4", "https://www.youtube.com/watch?v=c", DownloadType.AUDIO, createdAt = 400),
            item("5", "https://example-video-site.example/watch/123", DownloadType.VIDEO, createdAt = 50),
            item("6", "https://www.youtube.com/shorts/d", DownloadType.VIDEO, createdAt = 250)
        )
        val folders = SourceFolders.groupVideos(downloads)

        assertEquals(listOf("YouTube", "X", "example-video-site.example"), folders.map { it.name })
        val youtube = folders.first()
        assertEquals(3, youtube.count)
        assertEquals("Newest first inside the folder", listOf("2", "6", "1"), youtube.items.map { it.id })
        assertTrue("audios never go into folders", folders.flatMap { it.items }.none { it.type == DownloadType.AUDIO })
        assertEquals("YouTube • 3 vídeos", SourceFolders.title(youtube))
        assertEquals("X • 1 vídeo", SourceFolders.title(folders[1]))
        assertEquals(downloads.count { it.type == DownloadType.VIDEO }, folders.sumOf { it.count })
    }

    @Test
    fun countLabelsSingularAndPlural() {
        assertEquals("1 vídeo", SourceFolders.countLabel(1))
        assertEquals("0 vídeos", SourceFolders.countLabel(0))
        assertEquals("12 vídeos", SourceFolders.countLabel(12))
    }

    @Test
    fun emptyOrAudioOnlyHistoryHasNoFolders() {
        assertEquals(emptyList<SourceFolders.Folder>(), SourceFolders.groupVideos(emptyList()))
        val audioOnly = listOf(item("a", "https://youtu.be/a", DownloadType.AUDIO, 1))
        assertEquals(emptyList<SourceFolders.Folder>(), SourceFolders.groupVideos(audioOnly))
    }

    @Test
    fun existingDownloadsAreGroupedFromTheirStoredLinkWithoutAnyNewField() {
        // DownloadItem has no platform/folder field: the folder comes only
        // from sourceUrl, which Room already stores for every old download.
        val fields = DownloadItem::class.java.declaredFields.map { it.name }
        assertTrue(fields.none { it.contains("folder", ignoreCase = true) || it.contains("platform", ignoreCase = true) })
        val restored = item("old", "https://fb.watch/xyz/", DownloadType.VIDEO, 1)
        assertEquals("Facebook", SourceFolders.groupVideos(listOf(restored)).single().name)
    }

    @Test
    fun audiosFilterLogicIsUnchanged() {
        val home = listOfNotNull(
            System.getProperty("ud.src")?.let { File(it, "com/universaldownloader/ui/HomeScreen.kt") },
            File("src/main/java/com/universaldownloader/ui/HomeScreen.kt"),
            File("app/src/main/java/com/universaldownloader/ui/HomeScreen.kt")
        ).first { it.isFile }.readText()
        assertTrue(home.contains("RecentFilter.AUDIO -> downloads.filter { it.type == DownloadType.AUDIO }"))
        assertTrue(home.contains("RecentFilter.VIDEO -> downloads.filter { it.type == DownloadType.VIDEO }"))
    }

    private fun item(id: String, url: String, type: DownloadType, createdAt: Long) = DownloadItem(
        id = id, title = "t$id", sourceUrl = url, type = type, qualityLabel = "1080p", progress = 100,
        status = DownloadStatus.COMPLETED, filePath = null, totalBytes = 0, downloadedBytes = 0,
        thumbnailUrl = null, errorMessage = null, createdAt = createdAt
    )
}
