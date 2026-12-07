package com.universaldownloader.core.model

/**
 * v1.0.8 — política única de qualidades oferecidas (usada pelo yt-dlp e
 * pelos extratores de fallback):
 *
 * - **Piso 720p:** quando a fonte tem 720p ou mais, nada abaixo de 720p
 *   é oferecido.
 * - **Teto 2160p (4K):** como no Seal (`res:2160` é o maior sorter dele).
 *   Alturas acima (ex.: 4320p) não são oferecidas.
 * - **Fonte sem 720p:** oferece só a MAIOR altura existente (até 2160) —
 *   nunca inventa qualidade e nunca deixa a lista vazia se houver vídeo.
 *
 * Função pura (sem Android), testada em JVM.
 */
object QualityPolicy {
    const val MIN_HEIGHT = 720
    const val MAX_HEIGHT = 2160

    fun offer(formats: List<VideoFormat>): List<VideoFormat> {
        if (formats.isEmpty()) return emptyList()
        val inRange = formats.filter { it.height in MIN_HEIGHT..MAX_HEIGHT }
        if (inRange.isNotEmpty()) return inRange.sortedBy { it.height }
        val belowCap = formats.filter { it.height in 1 until MIN_HEIGHT }
        if (belowCap.isNotEmpty()) {
            val max = belowCap.maxOf { it.height }
            return belowCap.filter { it.height == max }
        }
        // Só existe acima de 2160 (raro): oferece a menor delas.
        val min = formats.minOf { it.height }
        return formats.filter { it.height == min }
    }
}
