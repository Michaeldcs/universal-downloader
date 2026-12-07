package com.universaldownloader.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Identidade visual "Liquid Glass": tema escuro e neutro (quase preto,
 * levemente azulado), sem neon. O contraste vem de superfícies de vidro
 * translúcidas e de uma única pílula branca para a ação principal — nada de
 * gradientes azul/roxo, botões gigantes ou bordas brilhantes grossas.
 */

val GlassBackground = Color(0xFF0A0D13)
val GlassSurfaceDark = Color(0xFF12161F)
val GlassCard = Color(0xFF1A2029)
val AccentSoft = Color(0xFF9DB9E8)
val TextPrimary = Color(0xFFF2F4F8)
val TextSecondary = Color(0xFF9AA3B2)
val TextMuted = Color(0xFF6E7787)
val SuccessSoft = Color(0xFF8FCB9B)
val ErrorSoft = Color(0xFFE8A7AE)
val PillWhite = Color(0xFFF5F7FA)
val OnPill = Color(0xFF0A0D13)

private val DarkColorScheme = darkColorScheme(
    primary = AccentSoft,
    onPrimary = Color(0xFF0A0D13),
    secondary = Color(0xFF7C8AA0),
    onSecondary = Color.White,
    tertiary = AccentSoft,
    background = GlassBackground,
    onBackground = TextPrimary,
    surface = GlassSurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = GlassCard,
    onSurfaceVariant = TextSecondary,
    error = ErrorSoft,
    onError = Color(0xFF0A0D13)
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

/** Tema do app — sempre escuro, seguindo a identidade Liquid Glass. */
@Composable
fun UniversalDownloaderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        shapes = AppShapes,
        content = content
    )
}
