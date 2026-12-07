package com.universaldownloader.core.extractors

import android.content.Context
import android.content.ContextWrapper
import com.fasterxml.jackson.databind.ObjectMapper
import com.universaldownloader.core.VideoExtractor
import com.universaldownloader.core.download.YtDlpDownloader
import com.universaldownloader.core.extractors.SocialExtractor.Companion.YtFormat
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat as YtVideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo as YtVideoInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * v1.0.10 (amendment) — UNIVERSAL LINK: any http(s) link reaches yt-dlp
 * (site extractor or GENERIC extractor), verbatim and anonymous; a link is
 * only reported as failed after that extraction genuinely failed, and the
 * message says extraction failed — never "site not supported".
 *
 * The unknown site is a FIXTURE (`.example` is a reserved TLD), not a real
 * site; yt-dlp is replaced by a fake `infoBlock`.
 */
class UniversalLinkTest {

    private val unknownSite = "https://example-video-site.example/watch/123"

    @Before
    fun reset() {
        GenericExtractorFallback.clearMemory()
        YouTubeBotCheck.clearMemory()
    }

    @After
    fun clear() = GenericExtractorFallback.clearMemory()

    // ------------------------------------------------------------ (a)

    @Test
    fun unknownSiteIsNotRefusedUpFront() {
        val ex = extractor { throw AssertionError("not called") }
        assertTrue("unknown site must be accepted", ex.supports(unknownSite))
        assertTrue(ex.supports("http://obscure.example/v?id=9#t=3"))
        listOf(
            "https://www.youtube.com/shorts/nmhYX5IeJDk", "https://x.com/a/status/1",
            "https://www.pinterest.com/pin/1/", "https://www.facebook.com/watch/?v=1",
            "https://www.instagram.com/reel/abc/", "https://www.tiktok.com/@a/video/1",
            "https://vimeo.com/1"
        ).forEach { assertTrue("known site still accepted: $it", ex.supports(it)) }
        // The only up-front refusal: input that is not a web link.
        assertFalse(ex.supports("not a link"))
        assertFalse(ex.supports("ftp://example.example/file.mp4"))
        assertFalse(ex.supports("https://"))
    }

    @Test
    fun unknownSiteReachesYtDlpGenericPathWithUrlVerbatim() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val ex = extractor { request ->
            commands += request.buildCommand()
            // What yt-dlp's GENERIC extractor typically returns for a plain
            // <video>/og:video file: no codecs, no height, no bitrate.
            genericInfo(format(url = "https://cdn.example/v/123.mp4", ext = "mp4"))
        }
        val result = ExtractorRegistryImpl(listOf(ex, directFileFallback)).extract(unknownSite)

        assertEquals("one yt-dlp call", 1, commands.size)
        assertEquals(
            "verbatim URL + the same anonymous args as v1.0.10, nothing else",
            listOf("--no-playlist", "-R", "1", "--socket-timeout", "5", unknownSite),
            commands.single()
        )
        val success = result as ExtractionResult.Success
        assertEquals(Platform.UNKNOWN, success.info.platform)
        assertEquals(unknownSite, success.info.url)
        assertEquals(listOf(SocialExtractor.GENERIC_BEST_LABEL), success.info.videoFormats.map { it.qualityLabel })
        assertFalse("no forced generic needed", GenericExtractorFallback.isForced(unknownSite))
    }

    @Test
    fun unknownSiteUsesYtDlpForcedGenericAfterSiteExtractorFails() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val ex = extractor { request ->
            val command = request.buildCommand()
            commands += command
            if (GenericExtractorFallback.FORCE_GENERIC_OPTION !in command) {
                throw YoutubeDLException("ERROR: [SomeSite] 123: Unable to extract video data")
            }
            genericInfo(format(url = "https://cdn.example/v/123.m3u8", ext = "mp4", height = 1080))
        }
        val result = ex.extract(unknownSite)

        assertEquals(2, commands.size)
        assertEquals(
            listOf("--no-playlist", "-R", "1", "--socket-timeout", "5", "--force-generic-extractor", unknownSite),
            commands[1]
        )
        assertTrue(result is ExtractionResult.Success)
        assertTrue(GenericExtractorFallback.isForced(unknownSite))
        // The download uses the same (generic) extractor as the analysis.
        val video = YtDlpDownloader.buildVideoRequest(unknownSite, "/tmp/v.%(ext)s", 1080).buildCommand()
        val audio = YtDlpDownloader.buildAudioRequest(unknownSite, "/tmp/a.%(ext)s", 192).buildCommand()
        assertTrue(GenericExtractorFallback.FORCE_GENERIC_OPTION in video)
        assertTrue(GenericExtractorFallback.FORCE_GENERIC_OPTION in audio)
        assertEquals(unknownSite, video.last())
        val other = YtDlpDownloader.buildVideoRequest("https://other.example/v/1", "/tmp/v.%(ext)s", 1080)
        assertFalse(GenericExtractorFallback.FORCE_GENERIC_OPTION in other.buildCommand())
    }

    // ------------------------------------------------------------ (b)

    @Test
    fun reportedFailedOnlyAfterGenericAttemptGenuinelyFails() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val ex = extractor { request ->
            commands += request.buildCommand()
            if (GenericExtractorFallback.FORCE_GENERIC_OPTION in request.buildCommand()) {
                throw YoutubeDLException("ERROR: [generic] Unsupported URL: $unknownSite")
            }
            throw YoutubeDLException("ERROR: [SomeSite] 123: Unable to extract video data")
        }
        val result = ExtractorRegistryImpl(listOf(ex, directFileFallback)).extract(unknownSite)

        assertEquals("site extractor, then generic extractor", 2, commands.size)
        assertTrue(GenericExtractorFallback.FORCE_GENERIC_OPTION in commands[1])
        val failure = result as ExtractionResult.Failure
        assertTrue(failure.message, failure.message.startsWith(GenericExtractorFallback.EXTRACTION_FAILED_MESSAGE))
        assertNotUnsupportedWording(failure.message)
        assertFalse(failure.needsLogin)
    }

    @Test
    fun genericUnsupportedUrlOnFirstAttemptIsExtractionFailureNotSiteUnsupported() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val ex = extractor { request ->
            commands += request.buildCommand()
            // yt-dlp already ran its GENERIC extractor and found no media.
            throw YoutubeDLException("ERROR: Unsupported URL: $unknownSite")
        }
        val result = ExtractorRegistryImpl(listOf(ex)).extract(unknownSite)

        assertEquals("generic already tried: no forced retry", 1, commands.size)
        val failure = result as ExtractionResult.Failure
        assertTrue(failure.message.startsWith(GenericExtractorFallback.EXTRACTION_FAILED_MESSAGE))
        assertNotUnsupportedWording(failure.message)
        assertTrue("other adapters may still try", failure.canFallback)
    }

    @Test
    fun noMediaInYtDlpAnswerIsExtractionFailureForUnknownSite() = runBlocking {
        val ex = extractor { genericInfo() } // metadata, zero formats, no url
        val failure = ex.extract(unknownSite) as ExtractionResult.Failure
        assertEquals(GenericExtractorFallback.EXTRACTION_FAILED_MESSAGE, failure.message)
        assertTrue(failure.canFallback)
    }

    @Test
    fun registryNeverSaysPlatformNotSupported() = runBlocking {
        val registry = ExtractorRegistryImpl(listOf(extractor { throw AssertionError("not called") }))
        val notLink = registry.extract("hello world") as ExtractionResult.Failure
        assertEquals(GenericExtractorFallback.NOT_A_LINK_MESSAGE, notLink.message)
        val empty = ExtractorRegistryImpl(emptyList()).extract(unknownSite) as ExtractionResult.Failure
        assertEquals(GenericExtractorFallback.EXTRACTION_FAILED_MESSAGE, empty.message)
        // No "site not supported" text or host gate left in the main sources.
        val main = sourceRoot()
        val offenders = main.walkTopDown().filter { it.extension == "kt" }
            .filter { it.readText().contains("Plataforma não suportada") || it.readText().contains("VIDEO_HOST_PATTERN") }
            .map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun forcedGenericIsOnlyForSitesWithoutDedicatedSupportAndNonDefinitiveErrors() {
        val err = "ERROR: [SomeSite] 1: Unable to extract video data"
        assertTrue(GenericExtractorFallback.shouldForceGeneric(unknownSite, false, err))
        assertFalse("known platform keeps its own fallbacks", GenericExtractorFallback.shouldForceGeneric(unknownSite, true, err))
        assertFalse(GenericExtractorFallback.shouldForceGeneric("https://youtu.be/nmhYX5IeJDk", false, err))
        assertFalse(GenericExtractorFallback.shouldForceGeneric(unknownSite, false, "ERROR: Unsupported URL: x"))
        assertFalse(GenericExtractorFallback.shouldForceGeneric(unknownSite, false, "ERROR: This video is DRM protected"))
        assertFalse(GenericExtractorFallback.shouldForceGeneric(unknownSite, false, "ERROR: Private video"))
    }

    @Test
    fun genericFormatMappingNeverInventsQuality() {
        fun f(url: String, ext: String?, height: Int = 0, vcodec: String? = null, acodec: String? = null, abr: Int = 0) =
            YtFormat(null, url, ext, vcodec, acodec, height, abr, null, 0)

        // Unknown height → exactly one "Melhor" option, non-HLS MP4 preferred.
        val (v1, a1) = SocialExtractor.mapGenericFormatsPure(
            listOf(f("https://c.example/a.m3u8", "mp4"), f("https://c.example/a.mp4", "mp4"), f("https://c.example/a.webm", "webm"))
        )
        assertEquals(listOf("Melhor"), v1.map { it.qualityLabel })
        assertEquals("https://c.example/a.mp4", v1.single().url)
        assertTrue(a1.isEmpty())

        // Known heights with unknown codecs → QualityPolicy (720 floor, 2160 cap).
        val (v2, _) = SocialExtractor.mapGenericFormatsPure(
            listOf(f("https://c.example/480.mp4", "mp4", 480), f("https://c.example/1080.mp4", "mp4", 1080),
                f("https://c.example/4320.mp4", "mp4", 4320))
        )
        assertEquals(listOf("1080p"), v2.map { it.qualityLabel })

        // Audio-only page (podcast mp3): offered, unknown bitrate shown as 128 only.
        val (v3, a3) = SocialExtractor.mapGenericFormatsPure(
            listOf(f("https://c.example/ep.mp3", "mp3"), f("https://c.example/sb", "mhtml", vcodec = "none", acodec = "none"))
        )
        assertTrue(v3.isEmpty())
        assertEquals(listOf(128), a3.map { it.bitrateKbps })
        assertEquals("audio/mpeg", a3.single().mimeType)
    }

    // ---------------------------------------------------------- helpers

    /**
     * Stand-in for the later fallbacks (DirectExtractor takes only direct
     * .mp4/.webm/.mov/.m3u8 links): it must never claim the unknown page.
     */
    private val directFileFallback = object : VideoExtractor {
        override fun supports(url: String) =
            listOf(".mp4", ".webm", ".mov", ".m3u8").any { url.substringBefore("?").lowercase().endsWith(it) }
        override suspend fun extract(url: String): ExtractionResult = throw AssertionError("not for $url")
    }

    private fun assertNotUnsupportedWording(message: String) {
        val lower = message.lowercase()
        listOf("não suportad", "nao suportad", "unsupported", "não é reconhecido").forEach {
            assertFalse("must not imply the site is unsupported: $message", lower.contains(it))
        }
    }

    private fun sourceRoot(): File = listOfNotNull(
        System.getProperty("ud.src")?.let(::File), File("src/main/java"), File("app/src/main/java")
    ).first { it.isDirectory }

    // VideoFormat/VideoInfo are all-`val` Jackson models (youtubedl-android
    // 0.18.1): no setters, no constructor args. Fixtures are built the way
    // the library itself builds them — by deserializing JSON.
    private val mapper = ObjectMapper()

    private fun jsonString(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun format(url: String, ext: String?, height: Int = 0): YtVideoFormat =
        mapper.readValue(
            """{"url":${jsonString(url)},"ext":${ext?.let(::jsonString) ?: "null"},"height":$height}""",
            YtVideoFormat::class.java
        )

    private fun genericInfo(vararg formats: YtVideoFormat): YtVideoInfo {
        val formatsJson = formats.joinToString(",", "[", "]") { mapper.writeValueAsString(it) }
        return mapper.readValue(
            """{"title":"Fixture video","formats":$formatsJson}""",
            YtVideoInfo::class.java
        )
    }

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private fun fakeContext(): Context {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, FakeContext::class.java) as Context
    }

    private fun readyEngine(): YtDlpEngine = runBlocking {
        val engine = YtDlpEngine.createForTest(
            initBlock = {},
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            lastUpdateAttemptMs = { System.currentTimeMillis() }
        )
        assertTrue(engine.awaitReady(10_000) is YtDlpEngine.State.Ready)
        engine
    }

    private fun extractor(block: (YoutubeDLRequest) -> YtVideoInfo) =
        SocialExtractor(fakeContext(), OkHttpClient(), readyEngine(), infoBlock = block, botCheckRetryDelayMs = 0L)
}
