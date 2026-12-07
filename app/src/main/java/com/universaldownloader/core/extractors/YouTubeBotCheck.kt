package com.universaldownloader.core.extractors

import java.util.concurrent.ConcurrentHashMap

/**
 * v1.0.9 — política do YouTube para o yt-dlp (e a NewPipe de fallback).
 *
 * O problema real no aparelho: um vídeo PÚBLICO falhava com
 * `[youtube] …: Sign in to confirm you're not a bot` — o "bot-check" que o
 * YouTube aplica ao cliente WEB. Como a mensagem tem "Sign in" e "cookies",
 * o app a confundia com "exige login" (needsLogin) e mandava o usuário
 * conectar a conta — o que não resolve (o app não usa cookies, por regra).
 *
 * Correção, sem cookies, sem tokens, sem JavaScript:
 * - o yt-dlp tenta primeiro o cliente ANDROID do YouTube
 *   (`--extractor-args "youtube:player_client=android,web"`), que quase
 *   nunca cai no bot-check para vídeos públicos; o web fica de reserva;
 * - bot-check é falha TRANSITÓRIA: tenta o próximo cliente
 *   ([CLIENT_ATTEMPTS]) e, no fim, os clientes padrão do próprio yt-dlp;
 * - a mensagem final diz que o YouTube pediu confirmação de robô e para
 *   tentar de novo — nunca "exige login" para vídeo público. `needsLogin`
 *   fica só para conteúdo realmente privado, com restrição de idade ou
 *   exclusivo de membros ([isRealLoginRestriction]).
 *
 * Funções puras, testadas em JVM.
 */
object YouTubeBotCheck {

    /**
     * Ordem dos clientes do YouTube no yt-dlp. `null` = sem
     * `--extractor-args` (os clientes padrão que o próprio yt-dlp mantém
     * atualizados) — última rede de segurança.
     */
    val CLIENT_ATTEMPTS: List<String?> = listOf("android,web", "android", "web", null)

    /** Pausa entre tentativas após um bot-check (é por requisição). */
    const val RETRY_DELAY_MS = 1_200L

    /** Mensagem para vídeo público bloqueado pelo bot-check. */
    const val BOT_CHECK_MESSAGE =
        "O YouTube pediu uma confirmação de que você não é um robô e bloqueou esta " +
            "tentativa. O vídeo é público — não é preciso login. Toque em " +
            "\"Tentar novamente\" em alguns instantes."

    /** Valor de `--extractor-args` para a lista de clientes [clients]. */
    fun extractorArgs(clients: String): String = "youtube:player_client=$clients"

    fun isYouTubeUrl(url: String): Boolean {
        val host = runCatching { java.net.URL(url.trim()).host.lowercase() }.getOrNull() ?: return false
        return host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host == "youtube-nocookie.com" ||
            host.endsWith(".youtube-nocookie.com")
    }

    /**
     * Erro de bot-check ("Sign in to confirm you're not a bot", com
     * apóstrofo reto ou curvo) — ou a SignInConfirmNotBotException da NewPipe.
     */
    fun isBotCheck(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase().replace('’', '\'')
        return lower.contains("not a bot") ||
            lower.contains("confirm you're not a robot") ||
            lower.contains("signinconfirmnotbot")
    }

    /**
     * Restrições em que login de verdade seria necessário (o app não faz
     * login no yt-dlp): privado, restrição de idade, exclusivo de membros.
     * Bot-check NUNCA entra aqui.
     */
    fun isRealLoginRestriction(text: String?): Boolean {
        if (text.isNullOrBlank() || isBotCheck(text)) return false
        val lower = text.lowercase()
        return lower.contains("private video") || lower.contains("video is private") ||
            lower.contains("confirm your age") || lower.contains("age-restricted") ||
            lower.contains("age restricted") || lower.contains("inappropriate for some users") ||
            lower.contains("members-only") || lower.contains("join this channel") ||
            lower.contains("login required") || lower.contains("requires authentication")
    }

    // --------------------------------------- cliente que funcionou (memória)

    private const val DEFAULT_KEY = ""
    private val lastWorking = ConcurrentHashMap<String, String>()

    /** Guarda o cliente que funcionou na análise, para o download começar por ele. */
    fun remember(url: String, clients: String?) {
        lastWorking[url.trim()] = clients ?: DEFAULT_KEY
    }

    /** Ordem de tentativas para [url]: o que funcionou na análise primeiro. */
    fun attemptsFor(url: String): List<String?> {
        val cached = lastWorking[url.trim()] ?: return CLIENT_ATTEMPTS
        val first: String? = cached.takeIf { it != DEFAULT_KEY }
        return listOf(first) + CLIENT_ATTEMPTS.filter { it != first }
    }

    /** Só para testes. */
    internal fun clearMemory() = lastWorking.clear()
}
