package com.universaldownloader.browser

import com.universaldownloader.browser.BrowserPipPolicy.BackAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.0.9 — política do voltar e do picture-in-picture por host/caminho (sem JS). */
class BrowserPipPolicyTest {

    @Test
    fun videoPlatformHosts() {
        listOf(
            "https://www.youtube.com/watch?v=abc", "https://m.youtube.com/", "https://youtu.be/abc",
            "https://www.instagram.com/reel/xyz/", "https://www.tiktok.com/@u/video/1",
            "https://m.facebook.com/watch/?v=1", "https://fb.watch/abc/", "https://x.com/u/status/1",
            "https://twitter.com/u/status/1", "https://vimeo.com/76979871"
        ).forEach { assertTrue("Deveria ser plataforma de vídeo: $it", BrowserPipPolicy.isVideoPlatformHost(it)) }
        listOf("https://www.google.com", "https://notyoutube.com/watch?v=1", "about:blank", null, "")
            .forEach { assertFalse("Não deveria ser plataforma de vídeo: $it", BrowserPipPolicy.isVideoPlatformHost(it)) }
    }

    @Test
    fun videoPages() {
        assertTrue(BrowserPipPolicy.isVideoPage("https://m.youtube.com/watch?v=abc"))
        assertTrue(BrowserPipPolicy.isVideoPage("https://www.youtube.com/shorts/abc"))
        assertTrue(BrowserPipPolicy.isVideoPage("https://x.com/u/status/123"))
        assertTrue(BrowserPipPolicy.isVideoPage("https://vimeo.com/76979871"))
        assertFalse("Home do YouTube não é página de vídeo", BrowserPipPolicy.isVideoPage("https://m.youtube.com/"))
        assertFalse(BrowserPipPolicy.isVideoPage("https://www.google.com/search?q=v"))
    }

    @Test
    fun backOnVideoPageEntersPipEvenWithHistory() {
        assertEquals(BackAction.ENTER_PIP, BrowserPipPolicy.decideBack("https://m.youtube.com/watch?v=abc", canGoBack = true, pipAvailable = true))
    }

    @Test
    fun backWithHistoryGoesBack() {
        assertEquals(BackAction.GO_BACK, BrowserPipPolicy.decideBack("https://m.youtube.com/results?q=gato", canGoBack = true, pipAvailable = true))
        assertEquals(BackAction.GO_BACK, BrowserPipPolicy.decideBack("https://www.google.com/search?q=a", canGoBack = true, pipAvailable = true))
    }

    @Test
    fun backWithoutHistoryOnVideoHostEntersPipInsteadOfClosing() {
        assertEquals(BackAction.ENTER_PIP, BrowserPipPolicy.decideBack("https://m.youtube.com/", canGoBack = false, pipAvailable = true))
    }

    @Test
    fun backOnNonVideoPageCloses() {
        assertEquals(BackAction.CLOSE, BrowserPipPolicy.decideBack("https://www.google.com", canGoBack = false, pipAvailable = true))
    }

    @Test
    fun withoutPipSupportNeverEntersPip() {
        assertEquals(BackAction.GO_BACK, BrowserPipPolicy.decideBack("https://m.youtube.com/watch?v=abc", canGoBack = true, pipAvailable = false))
        assertEquals(BackAction.CLOSE, BrowserPipPolicy.decideBack("https://m.youtube.com/watch?v=abc", canGoBack = false, pipAvailable = false))
    }

    @Test
    fun autoEnterOnlyWithVisibleBrowserOnVideoHost() {
        assertTrue(BrowserPipPolicy.shouldAutoEnter(true, "https://www.tiktok.com/@u/video/1", true))
        assertFalse("Navegador oculto", BrowserPipPolicy.shouldAutoEnter(false, "https://www.tiktok.com/@u/video/1", true))
        assertFalse("Não é vídeo", BrowserPipPolicy.shouldAutoEnter(true, "https://www.google.com", true))
        assertFalse("Sem suporte", BrowserPipPolicy.shouldAutoEnter(true, "https://youtu.be/a", false))
    }
}
