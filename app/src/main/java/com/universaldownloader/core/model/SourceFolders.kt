package com.universaldownloader.core.model

/**
 * v1.0.11 — download FOLDERS by source platform ("Todos" view).
 *
 * Pure Kotlin (no Android), unit-tested on the JVM. Everything is derived
 * from the [DownloadItem.sourceUrl] that Room already stores for every
 * download, so:
 * - no database migration and no new column;
 * - downloads made before v1.0.11 are grouped at once (no re-download);
 * - folders survive app restarts (the source link is persisted);
 * - a folder "exists" as soon as it holds one video: nothing to create
 *   or clean up by hand.
 *
 * Folder-name rule ([folderNameFor]):
 * 1. The host matches a row of [PLATFORMS] (exact host or any subdomain
 *    of it, e.g. `m.youtube.com`, `vm.tiktok.com`) → that platform's name.
 *    A domain written as `name.*` matches that name under any TLD
 *    (`pinterest.com.br`, `pinterest.co.uk`, …).
 * 2. Otherwise → the site's registrable domain, lowercase, without `www.`
 *    / `m.` / `mobile.` (e.g. `https://www.example.com.br/v/1` →
 *    `example.com.br`, `https://video.example.org/x` → `example.org`).
 * 3. No usable host (not a web link, an IP address, `localhost`, a
 *    single-label host) → [OTHER] ("Outros").
 *
 * Only VIDEOS go into folders ([groupVideos]); audios stay in the "Áudios"
 * filter, exactly as before.
 */
object SourceFolders {

    /** Folder for links with no sensible site name. */
    const val OTHER = "Outros"

    /**
     * The ONE place that maps hosts to platform names: adding a platform is
     * one line. Hosts also match their subdomains. CDN hosts are listed for
     * direct-file downloads (the stored link is then the media file itself).
     */
    val PLATFORMS: List<Pair<String, List<String>>> = listOf(
        "YouTube" to listOf("youtube.com", "youtu.be", "youtube-nocookie.com", "googlevideo.com"),
        "Facebook" to listOf("facebook.com", "fb.watch", "fb.com", "fbcdn.net"),
        "Instagram" to listOf("instagram.com", "instagr.am", "cdninstagram.com"),
        "X" to listOf("x.com", "twitter.com", "twimg.com"),
        "TikTok" to listOf("tiktok.com", "tiktokv.com", "tiktokcdn.com"),
        "Pinterest" to listOf("pinterest.*", "pin.it", "pinimg.com"),
        "Vimeo" to listOf("vimeo.com", "vimeocdn.com"),
        "Dailymotion" to listOf("dailymotion.com", "dai.ly"),
        "Reddit" to listOf("reddit.com", "redd.it"),
        "Twitch" to listOf("twitch.tv"),
        "Threads" to listOf("threads.net", "threads.com"),
        "Kwai" to listOf("kwai.com", "kw.ai"),
        "Bilibili" to listOf("bilibili.com", "bilibili.tv", "b23.tv"),
        "SoundCloud" to listOf("soundcloud.com"),
        "Bluesky" to listOf("bsky.app"),
        "Rumble" to listOf("rumble.com"),
        "Streamable" to listOf("streamable.com"),
        "Tumblr" to listOf("tumblr.com"),
        "LinkedIn" to listOf("linkedin.com"),
        "Kick" to listOf("kick.com")
    )

    /** Two-label public suffixes, so `site.com.br` stays `site.com.br`, not `com.br`. */
    private val SECOND_LEVEL_SUFFIXES = setOf(
        "com.br", "net.br", "org.br", "gov.br", "edu.br", "art.br", "blog.br", "tv.br",
        "co.uk", "org.uk", "ac.uk", "gov.uk", "com.au", "net.au", "org.au",
        "co.jp", "ne.jp", "or.jp", "com.mx", "com.ar", "com.co", "com.pe", "com.cl",
        "co.in", "co.kr", "co.za", "com.tr", "com.cn", "com.tw", "com.hk", "co.nz",
        "com.pt", "com.es", "com.ve", "com.uy", "com.py", "com.bo", "com.ec"
    )

    private val STRIPPED_PREFIXES = listOf("www.", "m.", "mobile.")

    /** Lowercase host of [url], or null when it is not an http(s) link with a host. */
    fun hostOf(url: String): String? {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotBlank() }
    }

    /** Folder name for a download's source link (see the rule in the class doc). */
    fun folderNameFor(url: String): String {
        val host = hostOf(url) ?: return OTHER
        PLATFORMS.firstOrNull { (_, domains) -> domains.any { matches(host, it) } }
            ?.let { return it.first }
        return registrableDomain(host) ?: OTHER
    }

    private fun matches(host: String, domain: String): Boolean {
        if (domain.endsWith(".*")) {
            val name = domain.removeSuffix(".*")
            val labels = host.split('.')
            val registrable = registrableDomain(host) ?: return false
            // "name" must be the site label right before the public suffix.
            return registrable.substringBefore('.') == name && labels.contains(name)
        }
        return host == domain || host.endsWith(".$domain")
    }

    /** `video.example.com.br` → `example.com.br`; null for IPs, localhost, single labels. */
    internal fun registrableDomain(host: String): String? {
        var h = host
        STRIPPED_PREFIXES.forEach { if (h.startsWith(it)) h = h.removePrefix(it) }
        if (h.isBlank() || h == "localhost") return null
        if (h.startsWith("[") || h.contains(':')) return null // IPv6
        if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(h)) return null // IPv4
        val labels = h.split('.').filter { it.isNotEmpty() }
        if (labels.size < 2) return null
        val lastTwo = labels.takeLast(2).joinToString(".")
        return if (lastTwo in SECOND_LEVEL_SUFFIXES && labels.size >= 3) {
            labels.takeLast(3).joinToString(".")
        } else {
            lastTwo
        }
    }

    /** One folder of the "Todos" view: its name and its videos (newest first). */
    data class Folder(val name: String, val items: List<DownloadItem>) {
        val count: Int get() = items.size
        val countLabel: String get() = countLabel(count)
    }

    /**
     * Groups the VIDEO downloads by [folderNameFor] of their source link.
     * Audios are left out (they live in the "Áudios" filter). Items inside a
     * folder are newest first; folders are ordered by their newest item, so
     * the platform used most recently is on top.
     */
    fun groupVideos(downloads: List<DownloadItem>): List<Folder> =
        downloads.asSequence()
            .filter { it.type == DownloadType.VIDEO }
            .groupBy { folderNameFor(it.sourceUrl) }
            .map { (name, items) -> Folder(name, items.sortedByDescending { it.createdAt }) }
            .sortedWith(compareByDescending<Folder> { it.items.first().createdAt }.thenBy { it.name })

    /** "1 vídeo", "12 vídeos". */
    fun countLabel(count: Int): String = if (count == 1) "1 vídeo" else "$count vídeos"

    /** "YouTube • 12 vídeos". */
    fun title(folder: Folder): String = "${folder.name} • ${folder.countLabel}"
}
