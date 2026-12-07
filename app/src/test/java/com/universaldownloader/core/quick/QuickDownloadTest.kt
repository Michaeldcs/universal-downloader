package com.universaldownloader.core.quick

import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.VideoFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.0.11 — pure logic of the quick-download notification (fixtures only). */
class QuickDownloadTest {

    private val shorts = "https://youtu.be/nmhYX5IeJDk"
    private val m = QuickDownloadMachine

    // ------------------------------------------------- URL extraction

    @Test
    fun extractsFirstHttpUrlFromClipboardText() {
        assertEquals(shorts, ClipboardLinks.extractFirstUrl(shorts))
        assertEquals(shorts, ClipboardLinks.extractFirstUrl("olha isso: $shorts, muito bom!"))
        assertEquals("https://x.com/a/status/1", ClipboardLinks.extractFirstUrl("(https://x.com/a/status/1)"))
        assertEquals("http://a.example/v?id=1&t=2", ClipboardLinks.extractFirstUrl("http://a.example/v?id=1&t=2."))
        assertEquals("https://first.example/1",
            ClipboardLinks.extractFirstUrl("https://first.example/1 https://second.example/2"))
        assertEquals("https://example.com/v", ClipboardLinks.extractFirstUrl("HTTPS://example.com/v".replace("HTTPS", "https")))
    }

    @Test
    fun nonLinksGiveNothing() {
        listOf(null, "", "   ", "just some copied text", "www.youtube.com/watch?v=x",
            "ftp://example.com/file.mp4", "https://", "mailto:a@b.c", "youtu.be/abc")
            .forEach { assertNull("$it", ClipboardLinks.extractFirstUrl(it)) }
    }

    // ------------------------------------------------- choice parsing

    @Test
    fun choiceParsingHasNoDefault() {
        assertEquals(MediaChoice.VIDEO, MediaChoice.parse("VIDEO"))
        assertEquals(MediaChoice.AUDIO, MediaChoice.parse(" audio "))
        listOf(null, "", "mp3", "vídeo", "1").forEach { assertNull("$it", MediaChoice.parse(it)) }
        assertEquals(DownloadType.AUDIO, MediaChoice.AUDIO.downloadType)
        assertEquals(DownloadType.VIDEO, MediaChoice.VIDEO.downloadType)
    }

    // ------------------------------------------------- state machine

    @Test
    fun copiedNonLinkShowsNothing() {
        val idle = QuickState.Idle()
        assertEquals(QuickTransition(idle), m.reduce(idle, QuickEvent.ClipboardChanged("hello world")))
        assertEquals(QuickTransition(idle), m.reduce(idle, QuickEvent.ClipboardChanged(null)))
    }

    @Test
    fun fullHappyPathCopyPasteChooseDownload() {
        var s: QuickState = QuickState.Idle()
        s = m.reduce(s, QuickEvent.ClipboardChanged("veja $shorts")).state
        assertEquals(QuickState.Offered(shorts), s)
        s = m.reduce(s, QuickEvent.ConfirmOffered).state
        assertEquals(QuickState.Ready(shorts, null), s)
        s = m.reduce(s, QuickEvent.Choose("AUDIO")).state
        assertEquals(QuickState.Ready(shorts, MediaChoice.AUDIO), s)
        val t = m.reduce(s, QuickEvent.DownloadTapped)
        assertEquals(QuickState.Starting(shorts, MediaChoice.AUDIO), t.state)
        assertEquals(QuickEffect.StartDownload(shorts, MediaChoice.AUDIO), t.effect)
        val done = m.reduce(t.state, QuickEvent.Started)
        assertEquals(QuickState.Idle(), done.state)
        assertEquals(QuickEffect.Hide, done.effect)
    }

    @Test
    fun downloadWithoutChoiceNeverStarts() {
        val ready = QuickState.Ready(shorts, null)
        val t = m.reduce(ready, QuickEvent.DownloadTapped)
        assertNull("no download without a choice", t.effect)
        assertEquals(QuickState.Ready(shorts, null, QuickDownloadMachine.HINT_CHOOSE_FIRST), t.state)
        // An invalid choice value is ignored (still no choice).
        assertEquals(ready, m.reduce(ready, QuickEvent.Choose("mp4")).state)
        // Download in states without a link does nothing.
        assertNull(m.reduce(QuickState.Idle(), QuickEvent.DownloadTapped).effect)
        assertNull(m.reduce(QuickState.Offered(shorts), QuickEvent.DownloadTapped).effect)
    }

    @Test
    fun typedTextMustBeALinkToProceed() {
        val t = m.reduce(QuickState.Idle(), QuickEvent.LinkTyped("not a link"))
        assertEquals(QuickState.Idle(QuickDownloadMachine.HINT_NOT_A_LINK), t.state)
        assertNull(t.effect)
        val ok = m.reduce(QuickState.Idle(), QuickEvent.LinkTyped("  $shorts  "))
        assertEquals(QuickState.Ready(shorts, null), ok.state)
        // Typing a new link resets the choice.
        val replaced = m.reduce(QuickState.Ready(shorts, MediaChoice.VIDEO), QuickEvent.LinkTyped("https://x.com/a/status/9"))
        assertEquals(QuickState.Ready("https://x.com/a/status/9", null), replaced.state)
    }

    @Test
    fun explicitPasteReadsClipboardAndReportsMissingLink() {
        assertEquals(QuickState.Ready(shorts), m.reduce(QuickState.Idle(), QuickEvent.PasteFromClipboard(shorts)).state)
        assertEquals(
            QuickState.Idle(QuickDownloadMachine.HINT_NO_LINK_IN_CLIPBOARD),
            m.reduce(QuickState.Idle(), QuickEvent.PasteFromClipboard("texto")).state
        )
    }

    @Test
    fun failureReturnsToReadyKeepingChoiceAndMessage() {
        val starting = QuickState.Starting(shorts, MediaChoice.VIDEO)
        val t = m.reduce(starting, QuickEvent.StartFailed("O YouTube pediu confirmação"))
        assertEquals(QuickState.Ready(shorts, MediaChoice.VIDEO, "O YouTube pediu confirmação"), t.state)
        // While starting, other taps are ignored (no double start).
        assertEquals(QuickTransition(starting), m.reduce(starting, QuickEvent.DownloadTapped))
        assertEquals(QuickTransition(starting), m.reduce(starting, QuickEvent.ClipboardChanged("https://other.example/1")))
    }

    @Test
    fun dismissHidesAndResets() {
        val t = m.reduce(QuickState.Ready(shorts, MediaChoice.AUDIO), QuickEvent.Dismiss)
        assertEquals(QuickState.Idle(), t.state)
        assertEquals(QuickEffect.Hide, t.effect)
    }

    @Test
    fun buttonsNeverExceedAndroidLimitAndMarkTheChoice() {
        val states = listOf(
            QuickState.Idle(), QuickState.Offered(shorts), QuickState.Ready(shorts),
            QuickState.Ready(shorts, MediaChoice.VIDEO), QuickState.Starting(shorts, MediaChoice.AUDIO)
        )
        states.forEach { assertTrue("$it", m.actionsFor(it).size <= 3) }
        assertEquals(
            listOf(QuickAction.CHOOSE_VIDEO, QuickAction.CHOOSE_AUDIO, QuickAction.DOWNLOAD),
            m.actionsFor(QuickState.Ready(shorts))
        )
        val video = QuickState.Ready(shorts, MediaChoice.VIDEO)
        assertEquals("● Vídeo", m.label(QuickAction.CHOOSE_VIDEO, video))
        assertEquals("○ Áudio", m.label(QuickAction.CHOOSE_AUDIO, video))
        assertEquals("○ Vídeo", m.label(QuickAction.CHOOSE_VIDEO, QuickState.Ready(shorts)))
        assertTrue(m.actionsFor(QuickState.Starting(shorts, MediaChoice.VIDEO)).isEmpty())
    }

    @Test
    fun stateSurvivesEncodeDecode() {
        listOf(
            QuickState.Idle(), QuickState.Idle("x"), QuickState.Offered(shorts),
            QuickState.Ready(shorts), QuickState.Ready(shorts, MediaChoice.AUDIO, "hint"),
            QuickState.Starting(shorts, MediaChoice.VIDEO)
        ).forEach { assertEquals(it, m.decode(m.encode(it))) }
        listOf(null, "", "garbage", "READY", "STARTING\u001Fhttps://a.example/1\u001FMP4")
            .forEach { assertEquals(QuickState.Idle(), m.decode(it)) }
    }

    // ------------------------------------------------- notification texts

    @Test
    fun progressTitleFallsBackToFileNameThenGeneric() {
        assertEquals("Meu vídeo", DownloadNotificationText.progressTitle("  Meu vídeo ", "a.mp4"))
        assertEquals("clip_123.mp4", DownloadNotificationText.progressTitle(null, "/tmp/dl/clip_123.mp4"))
        assertEquals("clip_123.mp4", DownloadNotificationText.progressTitle("", "clip_123.mp4"))
        assertEquals("clip.mp4", DownloadNotificationText.progressTitle("Vídeo", "clip.mp4")) // placeholder title
        assertEquals("Vídeo", DownloadNotificationText.progressTitle("Vídeo", null))
        assertEquals("Download", DownloadNotificationText.progressTitle(null, null))
        assertEquals("Baixando áudio… 42%", DownloadNotificationText.progressText(DownloadType.AUDIO, 42))
        assertEquals("Preparando o vídeo…", DownloadNotificationText.progressText(DownloadType.VIDEO, 0))
    }

    @Test
    fun completionNamesThePlatformFolderForVideosAndAudiosForAudio() {
        assertEquals("YouTube", DownloadNotificationText.destination(shorts, DownloadType.VIDEO))
        assertEquals("Música — na pasta YouTube",
            DownloadNotificationText.completionText("Música", shorts, DownloadType.VIDEO))
        assertEquals("example-video-site.example",
            DownloadNotificationText.destination("https://example-video-site.example/watch/123", DownloadType.VIDEO))
        assertEquals("Áudios", DownloadNotificationText.destination(shorts, DownloadType.AUDIO))
        assertEquals("Música — em Áudios", DownloadNotificationText.completionText("Música", shorts, DownloadType.AUDIO))
        assertEquals("Vídeo baixado", DownloadNotificationText.completionTitle(DownloadType.VIDEO))
        assertEquals("Áudio baixado", DownloadNotificationText.completionTitle(DownloadType.AUDIO))
        assertEquals("X — erro desconhecido", DownloadNotificationText.failureText("X", null))
    }

    @Test
    fun quickDefaultsMatchTheAppScreen() {
        fun f(h: Int, label: String = "${h}p") = VideoFormat(label, h, "https://c.example/$h.mp4", "video/mp4", null, false)
        assertEquals("1080p", QuickDefaults.videoQuality(listOf(f(720), f(1080), f(2160))))
        assertEquals("720p", QuickDefaults.videoQuality(listOf(f(720), f(1440))))
        assertEquals("2160p", QuickDefaults.videoQuality(listOf(f(1440), f(2160)))) // app rule: best offered
        assertEquals("Melhor", QuickDefaults.videoQuality(listOf(f(0, "Melhor"))))
        assertEquals("1080p", QuickDefaults.videoQuality(emptyList()))
        assertEquals("192", QuickDefaults.quality(MediaChoice.AUDIO, listOf(f(1080))))
    }
}
