package com.universaldownloader.core

import com.universaldownloader.core.model.AudioFormat
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.VideoFormat
import com.universaldownloader.core.model.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testes de unidade (JVM, sem Android) da seleção de streams do
 * [RepositoryImpl.chooseStreams] — a unidade responsável pelo
 * `startDownload`.
 *
 * Regra (rodada 2): no YouTube, download de VÍDEO prefere DASH como
 * caminho PRINCIPAL — vídeo-only na altura pedida + melhor áudio
 * (merge no worker) — e só usa o progressivo como fallback quando não
 * há vídeo-only naquela altura. Outras plataformas não mudam.
 */
class RepositoryStreamSelectionTest {

    private fun videoFormat(label: String, height: Int, videoOnly: Boolean) =
        VideoFormat(
            qualityLabel = label,
            height = height,
            url = "https://example.com/$label-${if (videoOnly) "dash" else "prog"}.mp4",
            mimeType = "video/mp4",
            sizeBytes = null,
            videoOnly = videoOnly
        )

    private fun audioFormat(kbps: Int) =
        AudioFormat(
            bitrateKbps = kbps,
            url = "https://example.com/audio-$kbps.m4a",
            mimeType = "audio/mp4",
            sizeBytes = null
        )

    private fun info(platform: Platform, video: List<VideoFormat>, audio: List<AudioFormat>) =
        VideoInfo(
            url = "https://example.com/watch",
            title = "Vídeo de teste",
            author = "",
            durationSeconds = 60,
            thumbnailUrl = null,
            platform = platform,
            videoFormats = video,
            audioFormats = audio
        )

    @Test
    fun youtubePrefersDashVideoOnlyAtRequestedHeightPlusBestAudio() {
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.YOUTUBE,
                listOf(
                    videoFormat("720p", 720, videoOnly = false),
                    videoFormat("720p", 720, videoOnly = true),
                    videoFormat("1080p", 1080, videoOnly = true)
                ),
                listOf(audioFormat(128), audioFormat(192))
            ),
            DownloadType.VIDEO,
            "720p"
        )
        assertEquals("https://example.com/720p-dash.mp4", result.videoUrl)
        assertTrue("Deveria ser vídeo-only (DASH)", result.videoOnly)
        assertEquals("https://example.com/audio-192.m4a", result.audioUrl)
        assertNull(result.audioBitrateKbps)
    }

    @Test
    fun youtubeFallsBackToProgressiveWhenNoVideoOnlyAtRequestedHeight() {
        // O caso do Big Buck Bunny na extração real: só 360p progressivo.
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.YOUTUBE,
                listOf(videoFormat("360p", 360, videoOnly = false)),
                emptyList()
            ),
            DownloadType.VIDEO,
            "360p"
        )
        assertEquals("https://example.com/360p-prog.mp4", result.videoUrl)
        assertTrue("Deveria ser progressivo (não DASH)", !result.videoOnly)
        assertNull("Progressivo não precisa de áudio separado", result.audioUrl)
    }

    @Test
    fun youtubeFallsBackToProgressiveAtRequestedHeightEvenIfDashExistsHigher() {
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.YOUTUBE,
                listOf(
                    videoFormat("1080p", 1080, videoOnly = false),
                    videoFormat("720p", 720, videoOnly = true)
                ),
                listOf(audioFormat(128))
            ),
            DownloadType.VIDEO,
            "1080p"
        )
        assertEquals("https://example.com/1080p-prog.mp4", result.videoUrl)
        assertTrue("Sem vídeo-only em 1080p, usa o progressivo 1080p", !result.videoOnly)
    }

    @Test
    fun youtubeUnknownQualityFallsBackToTallestFormat() {
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.YOUTUBE,
                listOf(
                    videoFormat("480p", 480, videoOnly = false),
                    videoFormat("1080p", 1080, videoOnly = true)
                ),
                listOf(audioFormat(128))
            ),
            DownloadType.VIDEO,
            "720p"
        )
        assertEquals("https://example.com/1080p-dash.mp4", result.videoUrl)
        assertTrue(result.videoOnly)
        assertEquals("https://example.com/audio-128.m4a", result.audioUrl)
    }

    @Test
    fun nonYoutubeKeepsOldBehavior_exactLabelProgressive() {
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.VIMEO,
                listOf(
                    videoFormat("720p", 720, videoOnly = false),
                    videoFormat("720p", 720, videoOnly = true)
                ),
                listOf(audioFormat(192))
            ),
            DownloadType.VIDEO,
            "720p"
        )
        assertEquals("https://example.com/720p-prog.mp4", result.videoUrl)
        assertTrue("Fora do YouTube, o progressivo continua valendo", !result.videoOnly)
        assertNull(result.audioUrl)
    }

    @Test
    fun audioSelectionUnchanged_bestAtOrBelowRequested() {
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.YOUTUBE,
                listOf(videoFormat("720p", 720, videoOnly = true)),
                listOf(audioFormat(128), audioFormat(160), audioFormat(320))
            ),
            DownloadType.AUDIO,
            "192"
        )
        assertEquals("https://example.com/audio-160.m4a", result.audioUrl)
        assertEquals(192, result.audioBitrateKbps)
        assertTrue(!result.videoOnly)
    }

    // ------------------------------------------------ v1.0.5 ---

    @Test
    fun neverPicksBelowRequestedWhenSourceHasIt() {
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.YOUTUBE,
                listOf(
                    videoFormat("720p", 720, videoOnly = true),
                    videoFormat("1080p", 1080, videoOnly = true),
                    videoFormat("2160p", 2160, videoOnly = true)
                ),
                listOf(audioFormat(128))
            ),
            DownloadType.VIDEO,
            "1440p"
        )
        // 1440p não existe: usa a menor ACIMA (2160p), nunca 1080p/720p.
        assertEquals("https://example.com/2160p-dash.mp4", result.videoUrl)
    }

    @Test
    fun mergePrefersM4aAudioOverOpus() {
        val opus = AudioFormat(bitrateKbps = 160, url = "https://example.com/opus.webm", mimeType = "audio/webm", sizeBytes = null)
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.YOUTUBE,
                listOf(videoFormat("1080p", 1080, videoOnly = true)),
                listOf(audioFormat(128), opus)
            ),
            DownloadType.VIDEO,
            "1080p"
        )
        assertEquals("https://example.com/audio-128.m4a", result.audioUrl)
    }

    @Test
    fun facebookDashVideoOnlyGetsMergedWithAudio() {
        val result = RepositoryImpl.chooseStreams(
            info(
                Platform.FACEBOOK,
                listOf(videoFormat("1080p", 1080, videoOnly = true), videoFormat("720p", 720, videoOnly = true)),
                listOf(audioFormat(96))
            ),
            DownloadType.VIDEO,
            "1080p"
        )
        assertEquals("https://example.com/1080p-dash.mp4", result.videoUrl)
        assertTrue(result.videoOnly)
        assertEquals("https://example.com/audio-96.m4a", result.audioUrl)
    }

    // ------------------------------------------------ v1.0.8 ---

    @Test
    fun explicitChoiceBuildsYtDlpFormatIds() {
        val video = videoFormat("1080p", 1080, videoOnly = true).copy(formatId = "137")
        val audio = audioFormat(128).copy(formatId = "140")
        val info = info(Platform.YOUTUBE, listOf(video), listOf(audio))
        assertEquals("137+140", RepositoryImpl.chooseStreams(info, DownloadType.VIDEO, "1080p", explicitFormat = true).ytdlpFormat)
        // Caminho rápido: nenhum -f.
        assertEquals(null, RepositoryImpl.chooseStreams(info, DownloadType.VIDEO, "1080p").ytdlpFormat)
    }

    @Test
    fun okHttpFallbackPrefersProgressiveOverHlsAtSameHeight() {
        val hls = videoFormat("720p", 720, videoOnly = false).copy(url = "https://video.twimg.com/a/pl/720.m3u8")
        val mp4 = videoFormat("720p", 720, videoOnly = false).copy(url = "https://video.twimg.com/a/vid/720.mp4")
        val result = RepositoryImpl.chooseStreams(info(Platform.X, listOf(hls, mp4), emptyList()), DownloadType.VIDEO, "720p")
        assertEquals("https://video.twimg.com/a/vid/720.mp4", result.videoUrl)
    }
}
