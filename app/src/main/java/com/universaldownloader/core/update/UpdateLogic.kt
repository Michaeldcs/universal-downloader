package com.universaldownloader.core.update

import com.universaldownloader.core.model.DownloadStatus

/**
 * v1.1.0 — APK self-update: PURE logic (no Android), unit-tested on the JVM.
 *
 * Source of truth: the anonymous GitHub releases API of
 * https://github.com/Michaeldcs/universal-downloader (`releases/latest`).
 * Free (no key, no account), anonymous (no cookie, session or login).
 * The Android glue (download, PackageInstaller, notifications, workers)
 * lives in `com.universaldownloader.update`.
 */

/** A dotted version ("v1.1.0", "1.0.11", "1.2.0-beta.1"), compared NUMERICALLY. */
data class AppVersion(val parts: List<Int>, val preRelease: String? = null) : Comparable<AppVersion> {

    override fun compareTo(other: AppVersion): Int {
        val size = maxOf(parts.size, other.parts.size)
        for (i in 0 until size) {
            val a = parts.getOrElse(i) { 0 }
            val b = other.parts.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        // Same numbers: a final release is newer than its pre-release.
        return when {
            preRelease == other.preRelease -> 0
            preRelease == null -> 1
            other.preRelease == null -> -1
            else -> preRelease.compareTo(other.preRelease)
        }
    }

    override fun toString(): String = parts.joinToString(".") + (preRelease?.let { "-$it" } ?: "")

    companion object {
        private val PATTERN = Regex("^[vV]?(\\d+(?:\\.\\d+)*)(?:[-+](.+))?$")

        /** null when [raw] is not a version (e.g. "latest", ""). */
        fun parse(raw: String?): AppVersion? {
            val match = PATTERN.matchEntire(raw?.trim().orEmpty()) ?: return null
            val parts = match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
            return AppVersion(parts, match.groupValues[2].takeIf { it.isNotEmpty() })
        }
    }
}

/** The parts of a GitHub release the updater needs. */
data class ReleaseInfo(
    val tag: String,
    val version: AppVersion,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long
)

object ReleaseParser {

    const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/Michaeldcs/universal-downloader/releases/latest"

    /** The APK link must be a release download of THIS repository on github.com. */
    private const val DOWNLOAD_PATH_PREFIX = "/Michaeldcs/universal-downloader/releases/download/"

    /**
     * `releases/latest` JSON → [ReleaseInfo]; null when it is a draft or
     * pre-release, the tag is not a version, or there is no usable `.apk`
     * asset. Prefers an asset named like "UniversalDownloader-…apk", then
     * any "release" APK, then the first APK.
     */
    fun parse(json: String): ReleaseInfo? {
        val root = runCatching { MiniJson.parse(json) }.getOrNull() as? Map<*, *> ?: return null
        if (root["draft"] == true || root["prerelease"] == true) return null
        val tag = root["tag_name"] as? String ?: return null
        val version = AppVersion.parse(tag) ?: return null
        val apks = (root["assets"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
            .mapNotNull { asset ->
                val name = asset["name"] as? String ?: return@mapNotNull null
                val url = asset["browser_download_url"] as? String ?: return@mapNotNull null
                if (!name.endsWith(".apk", ignoreCase = true) || !isAllowedUrl(url)) return@mapNotNull null
                Triple(name, url, (asset["size"] as? Number)?.toLong() ?: 0L)
            }
        val chosen = apks.firstOrNull { it.first.startsWith("UniversalDownloader", ignoreCase = true) }
            ?: apks.firstOrNull { it.first.contains("release", ignoreCase = true) }
            ?: apks.firstOrNull()
            ?: return null
        return ReleaseInfo(tag, version, chosen.first, chosen.second, chosen.third)
    }

    fun isAllowedUrl(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.host?.lowercase() == "github.com" &&
            uri.rawPath.orEmpty().startsWith(DOWNLOAD_PATH_PREFIX) && !uri.rawPath.contains("..")
    }
}

/** When to check, and whether an update may be installed now. */
object UpdatePolicy {

    /** About once a day (same rhythm as the yt-dlp self-update). */
    const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** Check if never checked, if a day passed, or if the clock went backwards. */
    fun shouldCheck(lastCheckMs: Long, nowMs: Long, force: Boolean = false): Boolean =
        force || lastCheckMs <= 0 || nowMs < lastCheckMs || nowMs - lastCheckMs >= CHECK_INTERVAL_MS

    /** Is [release] newer than the installed [currentVersionName]? Unparseable current → only if a real version. */
    fun isNewer(release: ReleaseInfo, currentVersionName: String?): Boolean {
        val current = AppVersion.parse(currentVersionName) ?: return false
        return release.version > current
    }

    enum class Block { ACTIVE_DOWNLOAD, APP_VISIBLE, NOTHING_READY }

    /**
     * Gate before starting an install: null = go. A download QUEUED or
     * DOWNLOADING (or a quick download being prepared) blocks it — the
     * install restarts the app and would kill the download, so it waits.
     * While the app is on screen an install is also deferred (installing
     * closes the app under the user); it runs when the app goes to the
     * background, or when the user taps the "update ready" notification.
     */
    fun installBlock(
        statuses: Collection<DownloadStatus>,
        quickDownloadPreparing: Boolean,
        appVisible: Boolean,
        apkReady: Boolean,
        userTappedInstall: Boolean = false
    ): Block? = when {
        !apkReady -> Block.NOTHING_READY
        quickDownloadPreparing || statuses.any { it == DownloadStatus.QUEUED || it == DownloadStatus.DOWNLOADING } ->
            Block.ACTIVE_DOWNLOAD
        appVisible && !userTappedInstall -> Block.APP_VISIBLE
        else -> null
    }

    /** The downloaded file is complete when its size matches the asset's (size unknown → accept non-empty). */
    fun isCompleteDownload(fileSize: Long, expectedSize: Long): Boolean =
        fileSize > 0 && (expectedSize <= 0 || fileSize == expectedSize)

    /** Local file name for a release APK (safe characters only). */
    fun apkFileName(version: AppVersion): String =
        "UniversalDownloader-v" + version.toString().replace(Regex("[^0-9A-Za-z._-]"), "_") + ".apk"
}

/**
 * Minimal JSON reader (objects, arrays, strings with escapes, numbers,
 * true/false/null) — enough for the GitHub release JSON, without a new
 * dependency and testable on the JVM (Android's org.json is not).
 */
object MiniJson {

    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value()
        reader.skipWs()
        require(reader.done()) { "trailing data at ${reader.pos}" }
        return value
    }

    private class Reader(val s: String) {
        var pos = 0
        fun done() = pos >= s.length
        fun skipWs() { while (pos < s.length && s[pos].isWhitespace()) pos++ }
        fun peek(): Char { skipWs(); require(pos < s.length) { "unexpected end" }; return s[pos] }

        fun value(): Any? = when (peek()) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> num()
        }

        private fun word(w: String, v: Any?): Any? {
            require(s.startsWith(w, pos)) { "bad literal at $pos" }
            pos += w.length
            return v
        }

        private fun obj(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            if (peek() == '}') { pos++; return map }
            while (true) {
                require(peek() == '"') { "key expected at $pos" }
                val key = str()
                require(peek() == ':') { "':' expected at $pos" }
                pos++
                map[key] = value()
                when (peek()) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> error("',' or '}' expected at $pos")
                }
            }
        }

        private fun arr(): List<Any?> {
            pos++ // [
            val list = ArrayList<Any?>()
            if (peek() == ']') { pos++; return list }
            while (true) {
                list += value()
                when (peek()) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> error("',' or ']' expected at $pos")
                }
            }
        }

        private fun str(): String {
            pos++ // "
            val sb = StringBuilder()
            while (true) {
                require(pos < s.length) { "unterminated string" }
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < s.length) { "bad escape" }
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= s.length) { "bad unicode escape" }
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Number {
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] in "+-.eE")) pos++
            val raw = s.substring(start, pos)
            require(raw.isNotEmpty()) { "value expected at $start" }
            return raw.toLongOrNull() ?: raw.toDouble()
        }
    }
}
