package com.universaldownloader.core.extractors

import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.extractors.SocialExtractor.Companion.YtFormat
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.QualityPolicy
import com.universaldownloader.core.model.VideoFormat
import com.universaldownloader.core.model.VideoInfo
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.0.8 — fixtures da mudança "yt-dlp primário" (direção do estudo do
 * Seal 1.13.1): política 720p–2160p, mapeamento do JSON do yt-dlp
 * (format_id, progressivo antes de HLS), erro real do yt-dlp, pin.it e a
 * cadeia de fallback com o yt-dlp na frente. Sem rede, sem Android.
 */
class YtDlpPrimaryTest {

    private fun v(height: Int, id: String = "$height") = VideoFormat(
        qualityLabel = "${height}p", height = height, url = "https://cdn/$id.mp4",
        mimeType = "video/mp4", sizeBytes = null, videoOnly = true, formatId = id
    )

    // ------------------------------------------------------ QualityPolicy ---

    @Test
    fun policyFloor720AndCeiling2160() {
        val offered = QualityPolicy.offer(listOf(v(360), v(480), v(720), v(1080), v(1440), v(2160), v(4320)))
        assertEquals(listOf(720, 1080, 1440, 2160), offered.map { it.height })
    }

    @Test
    fun policySourceWithout720OffersOnlyItsMax() {
        assertEquals(listOf(480), QualityPolicy.offer(listOf(v(240), v(360), v(480))).map { it.height })
        assertTrue(QualityPolicy.offer(emptyList()).isEmpty())
    }

    // ------------------------------------------ JSON do yt-dlp → formatos ---

    private fun yt(
        id: String, url: String, height: Int, vcodec: String = "avc1.64001F",
        acodec: String = "none", ext: String = "mp4", abr: Int = 0, size: Long? = null
    ) = YtFormat(id, url, ext, vcodec, acodec, height, abr, size, 30)

    /** X/Twitter: o yt-dlp devolve http-* (MP4) e hls-* (.m3u8) nas mesmas alturas. */
    @Test
    fun xPrefersProgressiveOverHlsAndKeepsFormatId() {
        val formats = listOf(
            yt("hls-2176", "https://video.twimg.com/ext_tw_video/1/pu/pl/720x1280/a.m3u8", 1280, acodec = "mp4a"),
            yt("http-2176", "https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/a.mp4", 1280, acodec = "mp4a"),
            yt("hls-950", "https://video.twimg.com/x/480.m3u8", 852, acodec = "mp4a"),
            yt("http-950", "https://video.twimg.com/x/480.mp4", 852, acodec = "mp4a")
        )
        val mapped = SocialExtractor.mapVideoFormatsPure(formats)
        assertEquals(listOf(852, 1280), mapped.map { it.height })
        assertTrue("Nunca deveria escolher o .m3u8 quando há MP4", mapped.none { it.url.contains(".m3u8") })
        assertEquals("http-2176", mapped.first { it.height == 1280 }.formatId)
    }

    /** YouTube: 360p progressivo + vídeo-only até 4320p → 720..2160 com IDs. */
    @Test
    fun youtubeOffersHdRangeWithIds() {
        val formats = listOf(
            yt("18", "https://rr.googlevideo.com/18", 360, acodec = "mp4a.40.2"),
            yt("136", "https://rr.googlevideo.com/136", 720),
            yt("137", "https://rr.googlevideo.com/137", 1080),
            yt("271", "https://rr.googlevideo.com/271", 1440, vcodec = "vp9", ext = "webm"),
            yt("313", "https://rr.googlevideo.com/313", 2160, vcodec = "vp9", ext = "webm"),
            yt("571", "https://rr.googlevideo.com/571", 4320, vcodec = "av01", ext = "mp4"),
            yt("140", "https://rr.googlevideo.com/140", 0, vcodec = "none", acodec = "mp4a.40.2", ext = "m4a", abr = 129),
            yt("251", "https://rr.googlevideo.com/251", 0, vcodec = "none", acodec = "opus", ext = "webm", abr = 129)
        )
        val videos = SocialExtractor.mapVideoFormatsPure(formats)
        assertEquals(listOf(720, 1080, 1440, 2160), videos.map { it.height })
        assertEquals(listOf("136", "137", "271", "313"), videos.map { it.formatId })
        assertTrue(videos.all { it.videoOnly })
        val audios = SocialExtractor.mapAudioFormatsPure(formats)
        assertEquals("Mesmo bitrate: prefere M4A", "140", audios.single().formatId)
    }

    @Test
    fun realErrorLineExtractsYtDlpMessage() {
        val raw = "WARNING: x\nERROR: [youtube] abc: Sign in to confirm you're not a bot\n"
        assertEquals("[youtube] abc: Sign in to confirm you're not a bot", SocialExtractor.realErrorLine(raw))
        assertNull(SocialExtractor.realErrorLine("sem linha de erro"))
    }

    // --------------------------------------------------------------- pin.it ---

    @Test
    fun pinItIsShareLinkAndResolvedPinIsNormalized() {
        val resolver = ShareLinkResolver(OkHttpClient())
        assertTrue(resolver.isShareLink("https://pin.it/3xAmPlE"))
        assertEquals(
            "https://www.pinterest.com/pin/123456789012345678/",
            ShareLinkResolver.normalizePinterestUrl(
                "https://br.pinterest.com/pin/123456789012345678/sent/?invite_code=abc&sender=1"
            )
        )
        assertEquals("https://x.com/a/status/1", ShareLinkResolver.normalizePinterestUrl("https://x.com/a/status/1"))
    }

    // ------------------------------------- cadeia com o yt-dlp na frente ---

    private class Stub(private val result: ExtractionResult) : VideoExtractor {
        var calls = 0
        override fun supports(url: String) = true
        override suspend fun extract(url: String): ExtractionResult { calls++; return result }
    }

    private fun success(platform: Platform) = ExtractionResult.Success(
        VideoInfo("https://x.com/a/status/1", "t", "", 10, null, platform, listOf(v(720)), emptyList())
    )

    @Test
    fun ytDlpSuccessStopsTheChain() = runBlocking {
        val ytdlp = Stub(success(Platform.X))
        val direct = Stub(ExtractionResult.Failure("direto", canFallback = true))
        val result = ExtractorRegistryImpl(listOf(ytdlp, direct)).extract("https://x.com/a/status/1")
        assertTrue(result is ExtractionResult.Success)
        assertEquals("Fallback não deveria rodar quando o yt-dlp acha", 0, direct.calls)
    }

    @Test
    fun ytDlpFailureFallsBackToOwnExtractor() = runBlocking {
        val ytdlp = Stub(ExtractionResult.Failure("yt-dlp falhou", canFallback = true, canRetry = true))
        val newPipe = Stub(success(Platform.YOUTUBE))
        val result = ExtractorRegistryImpl(listOf(ytdlp, newPipe)).extract("https://www.youtube.com/shorts/abc")
        assertTrue("O fallback deveria entregar: $result", result is ExtractionResult.Success)
        assertEquals(1, newPipe.calls)
    }
}
