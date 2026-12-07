package com.universaldownloader.core.quick

import com.universaldownloader.core.extractors.GenericExtractorFallback
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.SourceFolders
import com.universaldownloader.core.model.VideoFormat

/**
 * v1.0.11 — "quick download" from a notification (SnapTube-style behaviour,
 * reimplemented with standard Android notifications).
 *
 * Everything in this file is PURE Kotlin (no Android) and unit-tested on the
 * JVM: clipboard text → URL, the VIDEO/AUDIO choice, the notification state
 * machine, the buttons each state shows, the texts of the progress and
 * completion notifications, the default qualities, and a small codec that
 * persists the state. The Android glue lives in `com.universaldownloader.quick`.
 *
 * Always anonymous: a quick download is the same anonymous download as one
 * started in the app (no cookies, session, login or credential).
 */

/** The user's choice in the notification. There is NO default. */
enum class MediaChoice {
    VIDEO, AUDIO;

    val downloadType: DownloadType
        get() = if (this == VIDEO) DownloadType.VIDEO else DownloadType.AUDIO

    companion object {
        /** "VIDEO"/"video"/"AUDIO"/… → choice; anything else → null (no choice). */
        fun parse(raw: String?): MediaChoice? =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
    }
}

/** Clipboard / typed text → the first http(s) link, or null. */
object ClipboardLinks {
    private val CANDIDATE = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

    fun extractFirstUrl(text: CharSequence?): String? {
        if (text.isNullOrBlank()) return null
        return CANDIDATE.findAll(text)
            .map { it.value.trimEnd('.', ',', ')', ']', ';', '!', '?', '"', '\'') }
            .firstOrNull { GenericExtractorFallback.isWebUrl(it) }
    }
}

/** State of the quick-download notification. [hint] is a one-line message (error/instruction). */
sealed class QuickState {
    abstract val hint: String?

    /** Entry point: "Baixar um link" with Colar / Digitar link. */
    data class Idle(override val hint: String? = null) : QuickState()

    /** A copied link was detected (Android 8–9 watcher); the user may paste it. */
    data class Offered(val url: String, override val hint: String? = null) : QuickState()

    /** A link is pasted; the user must pick VIDEO or AUDIO, then Baixar. */
    data class Ready(
        val url: String,
        val choice: MediaChoice? = null,
        override val hint: String? = null
    ) : QuickState()

    /** Download requested: the link is being analysed before it is queued. */
    data class Starting(val url: String, val choice: MediaChoice) : QuickState() {
        override val hint: String? get() = null
    }
}

sealed class QuickEvent {
    /** The clipboard changed (automatic, Android 8–9 watcher): non-links show NOTHING. */
    data class ClipboardChanged(val text: CharSequence?) : QuickEvent()

    /** The user tapped "Colar" and the clipboard was read (explicit). */
    data class PasteFromClipboard(val text: CharSequence?) : QuickEvent()

    /** The user accepted the offered link. */
    object ConfirmOffered : QuickEvent()

    /** Text typed/pasted in the notification's text field (RemoteInput). */
    data class LinkTyped(val text: CharSequence?) : QuickEvent()

    /** VIDEO/AUDIO button (raw action value). */
    data class Choose(val raw: String?) : QuickEvent()

    /** The yellow "Baixar" button. */
    object DownloadTapped : QuickEvent()

    /** The download was queued; its own progress notification takes over. */
    object Started : QuickEvent()

    /** Analysis/queueing failed (message for the user). */
    data class StartFailed(val message: String) : QuickEvent()

    /** The user dismissed the quick notification. */
    object Dismiss : QuickEvent()
}

sealed class QuickEffect {
    data class StartDownload(val url: String, val choice: MediaChoice) : QuickEffect()

    /** Remove the quick notification (nothing to show). */
    object Hide : QuickEffect()
}

data class QuickTransition(val state: QuickState, val effect: QuickEffect? = null)

/** Buttons of the notification. Android shows at most 3 per notification. */
enum class QuickAction { PASTE_CLIPBOARD, TYPE_LINK, CONFIRM_PASTE, CHOOSE_VIDEO, CHOOSE_AUDIO, DOWNLOAD, DISMISS }

object QuickDownloadMachine {

    const val HINT_NOT_A_LINK = "Isto não é um link. Cole um endereço http:// ou https://."
    const val HINT_NO_LINK_IN_CLIPBOARD = "A área de transferência não tem um link."
    const val HINT_CHOOSE_FIRST = "Escolha Vídeo ou Áudio antes de baixar."

    fun reduce(state: QuickState, event: QuickEvent): QuickTransition {
        // While a download is being prepared, only its outcome matters.
        if (state is QuickState.Starting) {
            return when (event) {
                QuickEvent.Started -> QuickTransition(QuickState.Idle(), QuickEffect.Hide)
                is QuickEvent.StartFailed -> QuickTransition(QuickState.Ready(state.url, state.choice, event.message))
                QuickEvent.Dismiss -> QuickTransition(state) // cannot cancel mid-analysis; stays visible
                else -> QuickTransition(state)
            }
        }
        return when (event) {
            is QuickEvent.ClipboardChanged -> {
                val url = ClipboardLinks.extractFirstUrl(event.text) ?: return QuickTransition(state)
                when {
                    state is QuickState.Ready && state.url == url -> QuickTransition(state)
                    state is QuickState.Offered && state.url == url -> QuickTransition(state)
                    else -> QuickTransition(QuickState.Offered(url))
                }
            }
            is QuickEvent.PasteFromClipboard -> {
                val url = ClipboardLinks.extractFirstUrl(event.text)
                if (url == null) QuickTransition(withHint(state, HINT_NO_LINK_IN_CLIPBOARD))
                else QuickTransition(QuickState.Ready(url))
            }
            QuickEvent.ConfirmOffered ->
                if (state is QuickState.Offered) QuickTransition(QuickState.Ready(state.url))
                else QuickTransition(state)
            is QuickEvent.LinkTyped -> {
                val url = ClipboardLinks.extractFirstUrl(event.text)
                if (url == null) QuickTransition(withHint(state, HINT_NOT_A_LINK))
                else QuickTransition(QuickState.Ready(url))
            }
            is QuickEvent.Choose -> {
                val choice = MediaChoice.parse(event.raw)
                if (state is QuickState.Ready && choice != null) QuickTransition(state.copy(choice = choice, hint = null))
                else QuickTransition(state)
            }
            QuickEvent.DownloadTapped -> when {
                state !is QuickState.Ready -> QuickTransition(state)
                state.choice == null -> QuickTransition(state.copy(hint = HINT_CHOOSE_FIRST))
                else -> QuickTransition(
                    QuickState.Starting(state.url, state.choice),
                    QuickEffect.StartDownload(state.url, state.choice)
                )
            }
            QuickEvent.Started, is QuickEvent.StartFailed -> QuickTransition(state)
            QuickEvent.Dismiss -> QuickTransition(QuickState.Idle(), QuickEffect.Hide)
        }
    }

    private fun withHint(state: QuickState, hint: String): QuickState = when (state) {
        is QuickState.Idle -> state.copy(hint = hint)
        is QuickState.Offered -> state.copy(hint = hint)
        is QuickState.Ready -> state.copy(hint = hint)
        is QuickState.Starting -> state
    }

    /** Buttons for [state], in order (never more than 3 — Android's limit). */
    fun actionsFor(state: QuickState): List<QuickAction> = when (state) {
        is QuickState.Idle -> listOf(QuickAction.PASTE_CLIPBOARD, QuickAction.TYPE_LINK)
        is QuickState.Offered -> listOf(QuickAction.CONFIRM_PASTE, QuickAction.TYPE_LINK, QuickAction.DISMISS)
        is QuickState.Ready -> listOf(QuickAction.CHOOSE_VIDEO, QuickAction.CHOOSE_AUDIO, QuickAction.DOWNLOAD)
        is QuickState.Starting -> emptyList()
    }

    /** Button label; the chosen option is marked with ●, the other with ○. */
    fun label(action: QuickAction, state: QuickState): String {
        val choice = (state as? QuickState.Ready)?.choice
        return when (action) {
            QuickAction.PASTE_CLIPBOARD -> "Colar link"
            QuickAction.TYPE_LINK -> if (state is QuickState.Offered) "Outro link" else "Digitar link"
            QuickAction.CONFIRM_PASTE -> "Colar"
            QuickAction.CHOOSE_VIDEO -> (if (choice == MediaChoice.VIDEO) "● " else "○ ") + "Vídeo"
            QuickAction.CHOOSE_AUDIO -> (if (choice == MediaChoice.AUDIO) "● " else "○ ") + "Áudio"
            QuickAction.DOWNLOAD -> "⬇ Baixar"
            QuickAction.DISMISS -> "Fechar"
        }
    }

    /** Title and text of the quick notification for [state]. */
    fun content(state: QuickState): Pair<String, String> = when (state) {
        is QuickState.Idle -> "Baixar um link" to (state.hint ?: "Copie um link e toque em \"Colar link\".")
        is QuickState.Offered -> "Link copiado" to (state.hint ?: state.url)
        is QuickState.Ready -> {
            val text = state.hint ?: when (state.choice) {
                null -> "Escolha Vídeo ou Áudio e toque em Baixar."
                MediaChoice.VIDEO -> "Vídeo selecionado — toque em Baixar."
                MediaChoice.AUDIO -> "Áudio selecionado — toque em Baixar."
            }
            state.url to text
        }
        is QuickState.Starting -> state.url to
            (if (state.choice == MediaChoice.VIDEO) "Preparando o vídeo…" else "Preparando o áudio…")
    }

    // ---------------------------------------------------------------- codec

    private const val SEP = '\u001F'

    /** State → one line (SharedPreferences), so it survives process death. */
    fun encode(state: QuickState): String = when (state) {
        is QuickState.Idle -> listOf("IDLE", state.hint.orEmpty())
        is QuickState.Offered -> listOf("OFFERED", state.url, state.hint.orEmpty())
        is QuickState.Ready -> listOf("READY", state.url, state.choice?.name.orEmpty(), state.hint.orEmpty())
        is QuickState.Starting -> listOf("STARTING", state.url, state.choice.name)
    }.joinToString(SEP.toString()) { it.replace(SEP, ' ') }

    /** Inverse of [encode]; anything unreadable → Idle. */
    fun decode(raw: String?): QuickState {
        val p = raw?.split(SEP) ?: return QuickState.Idle()
        fun at(i: Int) = p.getOrNull(i)?.takeIf { it.isNotEmpty() }
        return when (p.firstOrNull()) {
            "OFFERED" -> at(1)?.let { QuickState.Offered(it, at(2)) }
            "READY" -> at(1)?.let { QuickState.Ready(it, MediaChoice.parse(at(2)), at(3)) }
            "STARTING" -> {
                val url = at(1)
                val choice = MediaChoice.parse(at(2))
                if (url != null && choice != null) QuickState.Starting(url, choice) else null
            }
            "IDLE" -> QuickState.Idle(at(1))
            else -> null
        } ?: QuickState.Idle()
    }
}

/** Texts of the download notifications (progress, completion, failure). */
object DownloadNotificationText {

    /** Title while downloading: the video/music title, else the file name, else "Download". */
    fun progressTitle(title: String?, fileName: String?): String =
        title?.trim()?.takeIf { it.isNotEmpty() && it != "Vídeo" }
            ?: fileName?.trim()?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
            ?: title?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Download"

    fun progressText(type: DownloadType, percent: Int): String {
        val what = if (type == DownloadType.AUDIO) "áudio" else "vídeo"
        return if (percent in 1..100) "Baixando $what… $percent%" else "Preparando o $what…"
    }

    /**
     * Where the finished download is listed in the app: the platform folder
     * ([SourceFolders.folderNameFor]) for a video; "Áudios" for audio (audios
     * never go into platform folders — same rule as the "Todos" view).
     */
    fun destination(sourceUrl: String, type: DownloadType): String =
        if (type == DownloadType.AUDIO) "Áudios" else SourceFolders.folderNameFor(sourceUrl)

    fun completionTitle(type: DownloadType): String =
        if (type == DownloadType.AUDIO) "Áudio baixado" else "Vídeo baixado"

    fun completionText(title: String?, sourceUrl: String, type: DownloadType): String {
        val name = progressTitle(title, null)
        val place = destination(sourceUrl, type)
        return if (type == DownloadType.AUDIO) "$name — em Áudios" else "$name — na pasta $place"
    }

    fun failureTitle(): String = "Falha no download"

    fun failureText(title: String?, error: String?): String {
        val name = progressTitle(title, null)
        val reason = error?.trim()?.takeIf { it.isNotEmpty() }?.take(160) ?: "erro desconhecido"
        return "$name — $reason"
    }
}

/** Qualities used by a quick download — the same defaults as the app screen. */
object QuickDefaults {
    /** The app's default MP3 bitrate (MainViewModel.selectedAudioBitrate). */
    const val AUDIO_BITRATE = "192"

    /**
     * Same rule as the app's default video quality: 1080p if offered, else
     * the best between 720p and 1080p, else the best offered (the list is
     * already limited by the 720p floor / 2160p cap). "1080p" if empty.
     */
    fun videoQuality(formats: List<VideoFormat>): String =
        formats.firstOrNull { it.height == 1080 }?.qualityLabel
            ?: formats.filter { it.height in 720..1080 }.maxByOrNull { it.height }?.qualityLabel
            ?: formats.maxByOrNull { it.height }?.qualityLabel
            ?: "1080p"

    fun quality(choice: MediaChoice, formats: List<VideoFormat>): String =
        if (choice == MediaChoice.AUDIO) AUDIO_BITRATE else videoQuality(formats)
}
