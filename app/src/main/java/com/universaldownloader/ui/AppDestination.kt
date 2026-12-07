package com.universaldownloader.ui

/**
 * v1.0.10 — the app's ONLY navigation destinations (pages of the pager in
 * [MainActivity], tabs of the Liquid Glass capsule). The former "Contas"
 * (Accounts) destination was removed: the app has no account connection
 * at all — downloads are always anonymous (paste a link, download).
 *
 * Order = pager page index = capsule tab order.
 */
enum class AppDestination(val label: String) {
    HOME("Início"),
    BROWSER("Navegador");

    val page: Int get() = ordinal

    companion object {
        /** Number of pager pages / capsule tabs (2). */
        val count: Int get() = entries.size

        fun fromPage(page: Int): AppDestination = entries.getOrElse(page) { HOME }
    }
}
