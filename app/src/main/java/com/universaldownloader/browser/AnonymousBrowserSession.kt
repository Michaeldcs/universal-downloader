package com.universaldownloader.browser

import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView

/**
 * v1.0.10 — the in-app Browser is ANONYMOUS ONLY.
 *
 * The app has no account connection at all, so the browser must not keep
 * a login/session either. This object is the ONLY place in the app that
 * touches the WebView cookie jar, and it only ever DELETES or REFUSES
 * data — it never reads, exports, copies or forwards a cookie, and nothing
 * here is used by extraction or download (yt-dlp never receives cookies,
 * a session or a credential; see YtDlpDownloader / SocialExtractor).
 *
 * - [prepare]: no third-party cookies for the WebView.
 * - [wipe]: deletes all WebView cookies and web storage (local/session
 *   storage, IndexedDB). Called when the browser is created and when it is
 *   disposed, so a session never survives between uses — like an
 *   incognito tab.
 */
object AnonymousBrowserSession {

    fun prepare(webView: WebView) {
        runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false) }
    }

    fun wipe() {
        runCatching { CookieManager.getInstance().removeAllCookies(null) }
        runCatching { WebStorage.getInstance().deleteAllData() }
    }
}
