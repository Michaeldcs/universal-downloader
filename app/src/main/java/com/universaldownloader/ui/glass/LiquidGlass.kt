package com.universaldownloader.ui.glass

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Núcleo visual "Liquid Glass" (estilo iOS 26) do Universal Downloader.
 *
 * Tudo aqui é Compose puro, sem bibliotecas novas. Efeitos:
 * - [AmbientBackground]: fundo escuro e neutro com manchas de luz suaves e
 *   dessaturadas que derivam lentamente — é o "conteúdo atrás do vidro".
 * - [GlassSurface]: superfície de vidro de verdade (dentro do possível no
 *   Android): uma cópia desfocada do fundo ambiente, recortada na forma da
 *   superfície e alinhada com a posição real dela na tela (vidro fosco), mais
 *   véu translúcido, borda fina luminosa, highlight superior e um reflexo de
 *   luz que segue o dedo ([touch glow]) com deformação elástica ao pressionar.
 * - [LiquidGlassNavBar]: cápsula flutuante com UMA ÚNICA bolha de vidro que
 *   viaja entre os itens, segue o dedo durante o swipe e se assenta com
 *   spring; estica ao se mover e comprime ao chegar.
 *
 * LIMITAÇÕES HONESTAS (Android/Compose):
 * - O Compose não tem "backdrop blur" nativo (desfocar o que está ATRÁS de
 *   uma superfície). O efeito fosco aqui é feito redesenhando o fundo
 *   ambiente dentro da superfície, desfocado e alinhado por posição — como
 *   o fundo é procedural (gradientes), o resultado é fiel; o que NÃO é
 *   desfocado é o conteúdo rolável que passa por trás (ex.: textos de uma
 *   lista atrás de um cartão) — nesses casos o véu translúcido cobre.
 * - O blur (RenderEffect) só existe a partir do Android 12 (API 31); abaixo
 *   disso o `Modifier.blur` não faz nada e o vidro vira só translúcido
 *   (o app continua funcionando, minSdk 26).
 * - Refração óptica real (distorção do que está atrás) não existe no
 *   Compose sem shaders customizados pesados; o que há é o brilho móvel e o
 *   highlight, que vendem a mesma sensação com custo de GPU mínimo.
 */

/** Cor base do fundo (quase preto, levemente azulado — nada de roxo neon). */
val GlassBackgroundColor = Color(0xFF0A0D13)

/** Fundo ambiente: base escura + manchas de luz dessaturadas em deriva lenta. */
@Composable
fun AmbientBackground(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "ambient")
    val driftA by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(16000, easing = FastOutSlowInEasing), RepeatMode.Reverse
        ), label = "driftA"
    )
    val driftB by transition.animateFloat(
        initialValue = 1f, targetValue = 0f,
        animationSpec = infiniteRepeatable(
            tween(21000, easing = FastOutSlowInEasing), RepeatMode.Reverse
        ), label = "driftB"
    )
    val driftC by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            tween(26000, easing = FastOutSlowInEasing), RepeatMode.Reverse
        ), label = "driftC"
    )
    Box(modifier = modifier.background(GlassBackgroundColor)) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val driftPx = { f: Float -> (f - 0.5f) * 56.dp.toPx() }
            // Mancha 1: azul-acinzentado, canto superior esquerdo.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF46586E).copy(alpha = 0.50f),
                        Color.Transparent
                    ),
                    center = Offset(w * 0.12f + driftPx(driftA), h * 0.10f),
                    radius = w * 0.60f
                ),
                radius = w * 0.60f,
                center = Offset(w * 0.12f + driftPx(driftA), h * 0.10f)
            )
            // Mancha 2: cinza-azulado frio, meio-direita.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF3E5A66).copy(alpha = 0.42f),
                        Color.Transparent
                    ),
                    center = Offset(w * 0.92f, h * 0.45f + driftPx(driftB)),
                    radius = w * 0.55f
                ),
                radius = w * 0.55f,
                center = Offset(w * 0.92f, h * 0.45f + driftPx(driftB))
            )
            // Mancha 3: cinza-violeta bem fraco, embaixo.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF5A4E6B).copy(alpha = 0.32f),
                        Color.Transparent
                    ),
                    center = Offset(w * 0.22f + driftPx(driftC), h * 0.88f),
                    radius = w * 0.55f
                ),
                radius = w * 0.55f,
                center = Offset(w * 0.22f + driftPx(driftC), h * 0.88f)
            )
            // Brilho suave no topo, quase branco.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.05f),
                        Color.Transparent
                    ),
                    center = Offset(w * 0.5f, -h * 0.05f),
                    radius = w * 0.75f
                ),
                radius = w * 0.75f,
                center = Offset(w * 0.5f, -h * 0.05f)
            )
        }
    }
}

/**
 * Superfície de vidro.
 *
 * @param frosted quando true, redesenha o [AmbientBackground] desfocado e
 *   alinhado com a posição real da superfície (efeito fosco). Use false em
 *   listas longas (custo de GPU) — o véu translúcido continua lá.
 * @param tint véu translúcido por cima do desfoque.
 * @param pressable quando true, a superfície encolhe elasticamente (0.97)
 *   enquanto o dedo está sobre ela.
 * @param onClick ação de toque (sem ripple do Material — o brilho do dedo
 *   já é o feedback).
 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(20.dp),
    frosted: Boolean = true,
    tint: Color = Color.White.copy(alpha = 0.08f),
    pressable: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    var surfaceOffset by remember { mutableStateOf(Offset.Zero) }
    var touchPos by remember { mutableStateOf<Offset?>(null) }
    var pressed by remember { mutableStateOf(false) }
    // Brilho que segue o dedo: entra rápido, some devagar ao soltar.
    val glowAlpha by animateFloatAsState(
        targetValue = if (touchPos != null) 1f else 0f,
        animationSpec = tween(durationMillis = if (touchPos != null) 120 else 600),
        label = "glowAlpha"
    )
    // Deformação elástica ao pressionar.
    val scale by animateFloatAsState(
        targetValue = if (pressed && pressable) 0.97f else 1f,
        animationSpec = spring(
            stiffness = Spring.StiffnessMediumLow,
            dampingRatio = Spring.DampingRatioMediumBouncy
        ),
        label = "pressScale"
    )
    val config = LocalConfiguration.current
    val screenWidth = config.screenWidthDp.dp
    val screenHeight = config.screenHeightDp.dp
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .graphicsLayer {
                shadowElevation = 10.dp.toPx()
                this.shape = shape
                clip = true
                scaleX = scale
                scaleY = scale
            }
            .onGloballyPositioned { surfaceOffset = it.positionInRoot() }
            // Observa o dedo SEM consumir os eventos: botões e campos
            // dentro da superfície continuam recebendo os toques.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        when (event.type) {
                            PointerEventType.Press -> {
                                val pos = event.changes.firstOrNull()?.position
                                if (pos != null) {
                                    touchPos = pos
                                    pressed = true
                                }
                            }
                            PointerEventType.Move -> {
                                touchPos = event.changes.firstOrNull()?.position ?: touchPos
                            }
                            PointerEventType.Release, PointerEventType.Exit -> {
                                touchPos = null
                                pressed = false
                            }
                        }
                    }
                }
            }
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick
                    )
                } else Modifier
            )
            .drawBehind {
                // Reflexo de luz que segue o dedo.
                val pos = touchPos
                if (pos != null && glowAlpha > 0.01f) {
                    val radius = size.maxDimension * 0.55f
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.30f * glowAlpha),
                                Color.White.copy(alpha = 0.08f * glowAlpha),
                                Color.Transparent
                            ),
                            center = pos,
                            radius = radius
                        ),
                        radius = radius,
                        center = pos
                    )
                }
            }
    ) {
        if (frosted) {
            // Cópia desfocada do fundo ambiente, alinhada com a posição
            // real da superfície na tela (vidro fosco).
            Box(
                modifier = Modifier
                    .size(screenWidth, screenHeight)
                    .graphicsLayer {
                        translationX = -surfaceOffset.x
                        translationY = -surfaceOffset.y
                    }
                    .blur(26.dp)
            ) {
                AmbientBackground(modifier = Modifier.fillMaxSize())
            }
        }
        // Véu translúcido.
        Box(modifier = Modifier.matchParentSize().background(tint))
        // Highlight superior — a "borda de luz" do vidro.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            Color.White.copy(alpha = 0.38f),
                            Color.Transparent
                        )
                    )
                )
        )
        // Borda fina luminosa.
        Box(
            modifier = Modifier
                .matchParentSize()
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = 0.28f),
                            Color.White.copy(alpha = 0.08f),
                            Color.White.copy(alpha = 0.16f)
                        )
                    ),
                    shape = shape
                )
        )
        content()
    }
}

/** Botão circular de vidro para ícones (toolbar, voltar, etc.). */
@Composable
fun GlassIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Color.White.copy(alpha = 0.85f),
    enabled: Boolean = true
) {
    GlassSurface(
        modifier = modifier.size(44.dp),
        shape = CircleShape,
        frosted = false,
        tint = Color.White.copy(alpha = 0.07f),
        pressable = true,
        onClick = if (enabled) onClick else null
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint.copy(alpha = if (enabled) 1f else 0.35f),
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

/** Botão principal: pílula branca sólida com texto escuro (estilo iOS). */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    small: Boolean = false
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = spring(
            stiffness = Spring.StiffnessMediumLow,
            dampingRatio = Spring.DampingRatioMediumBouncy
        ),
        label = "pillScale"
    )
    Box(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(
                color = if (enabled) Color(0xFFF5F7FA)
                else Color(0xFFF5F7FA).copy(alpha = 0.45f),
                shape = RoundedCornerShape(50)
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick
            )
            .padding(
                horizontal = if (small) 16.dp else 20.dp,
                vertical = if (small) 10.dp else 15.dp
            ),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = Color(0xFF0A0D13),
                    modifier = Modifier.size(if (small) 18.dp else 22.dp)
                )
            }
            Text(
                text = text,
                color = Color(0xFF0A0D13),
                fontWeight = FontWeight.Bold,
                fontSize = if (small) 14.sp else 16.sp
            )
        }
    }
}

/** Botão secundário: pílula de vidro com borda, texto branco. */
@Composable
fun GlassOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null
) {
    Box(
        modifier = modifier
            .border(
                width = 1.dp,
                color = Color.White.copy(alpha = 0.28f),
                shape = RoundedCornerShape(50)
            )
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(50))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }
            Text(
                text = text,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
        }
    }
}

/** Chip de qualidade: selecionado = pílula branca; senão, vidro translúcido. */
@Composable
fun GlassChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    // v1.0.5: versão compacta para a tela inicial caber sem rolar.
    compact: Boolean = false
) {
    Box(
        modifier = modifier
            .background(
                color = if (selected) Color(0xFFF5F7FA)
                else Color.White.copy(alpha = 0.07f),
                shape = RoundedCornerShape(50)
            )
            .then(
                if (!selected) Modifier.border(
                    width = 1.dp,
                    color = Color.White.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(50)
                ) else Modifier
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(
                horizontal = if (compact) 12.dp else 16.dp,
                vertical = if (compact) 7.dp else 10.dp
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) Color(0xFF0A0D13) else Color.White.copy(alpha = 0.85f),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            fontSize = if (compact) 13.sp else 14.sp
        )
    }
}

data class SegmentOption(val label: String, val icon: ImageVector)

/**
 * Controle segmentado (Vídeo / Áudio): uma cápsula de vidro com UMA ÚNICA
 * pílula branca que desliza entre as opções com spring. A pílula estica
 * enquanto viaja (a distância entre a posição animada e o alvo vira
 * stretch) e volta ao formato normal ao chegar.
 */
@Composable
fun GlassSegmentedControl(
    options: List<SegmentOption>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    // v1.0.5: altura ajustável (a tela inicial usa uma versão compacta).
    height: Dp = 56.dp
) {
    BoxWithConstraints(modifier = modifier.height(height)) {
        val itemWidth = maxWidth / options.size
        val pillPos by animateFloatAsState(
            targetValue = selectedIndex.toFloat(),
            animationSpec = spring(
                stiffness = Spring.StiffnessMediumLow,
                dampingRatio = Spring.DampingRatioMediumBouncy
            ),
            label = "segmentPill"
        )
        // Estica enquanto a pílula viaja; 1.0 em repouso.
        val stretch = 1f + 0.16f * abs(pillPos - selectedIndex.toFloat())
        val density = LocalDensity.current
        // Fundo da cápsula.
        GlassSurface(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(height / 2),
            frosted = true,
            tint = Color.White.copy(alpha = 0.06f)
        ) {}
        // A pílula única.
        Box(
            modifier = Modifier
                .offset {
                    with(density) {
                        IntOffset(
                            x = ((itemWidth * pillPos).toPx() + (itemWidth * 0.04f).toPx()).roundToInt(),
                            y = 4.dp.toPx().roundToInt()
                        )
                    }
                }
                .width(itemWidth * 0.92f)
                .height(height - 8.dp)
                .graphicsLayer {
                    scaleX = stretch
                    scaleY = 1f - 0.05f * (stretch - 1f) / 0.16f
                }
                .background(Color(0xFFF5F7FA), RoundedCornerShape((height - 8.dp) / 2))
        )
        // Rótulos por cima da pílula.
        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { index, option ->
                val selected = index == selectedIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = option.icon,
                            contentDescription = null,
                            tint = if (selected) Color(0xFF0A0D13)
                            else Color.White.copy(alpha = 0.65f),
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = option.label,
                            color = if (selected) Color(0xFF0A0D13)
                            else Color.White.copy(alpha = 0.65f),
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                    }
                }
            }
        }
    }
}

private data class NavTab(
    val label: String,
    val icon: ImageVector,
    val filledIcon: ImageVector
)

private val NavTabs = listOf(
    NavTab("Início", Icons.Outlined.Home, Icons.Filled.Home),
    NavTab("Navegador", Icons.Outlined.Language, Icons.Filled.Language),
    NavTab("Contas", Icons.Outlined.AccountCircle, Icons.Filled.AccountCircle)
)

/**
 * Navegação inferior flutuante em cápsula de vidro com UMA ÚNICA bolha de
 * vidro líquido.
 *
 * A bolha é um único objeto: a posição dela é derivada do estado do pager
 * (`currentPage + currentPageOffsetFraction`), então ela SEGUE O DEDO em
 * tempo real durante o swipe, viaja ao trocar de aba por toque e se assenta
 * com o spring do próprio pager ao soltar. Enquanto se move, estica
 * horizontalmente (`scaleX`) e comprime verticalmente (`scaleY`),
 * proporcional ao quanto falta para chegar — ao chegar, volta ao formato.
 */
@Composable
fun LiquidGlassNavBar(
    pagerState: PagerState,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = modifier.height(72.dp)
    ) {
        val itemWidth = maxWidth / NavTabs.size
        val itemWidthPx = with(density) { itemWidth.toPx() }
        val bubbleWidthPx = itemWidthPx * 0.80f
        val fraction = pagerState.currentPageOffsetFraction.coerceIn(-1f, 1f)
        val centerX = (pagerState.currentPage + fraction) * itemWidthPx + itemWidthPx / 2f
        // Estica ao se mover, comprime ao chegar.
        val stretch = 1f + 0.30f * abs(fraction)
        val squash = 1f - 0.10f * abs(fraction)

        // Cápsula de vidro.
        GlassSurface(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(36.dp),
            frosted = true,
            tint = Color.White.copy(alpha = 0.10f)
        ) {}

        // A bolha única.
        Box(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = (centerX - bubbleWidthPx / 2f).roundToInt(),
                        y = with(density) { 8.dp.toPx() }.roundToInt()
                    )
                }
                .size(
                    width = with(density) { bubbleWidthPx.toDp() },
                    height = 56.dp
                )
                .graphicsLayer {
                    scaleX = stretch
                    scaleY = squash
                }
                .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(28.dp))
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = 0.35f),
                            Color.White.copy(alpha = 0.10f)
                        )
                    ),
                    shape = RoundedCornerShape(28.dp)
                )
        ) {
            // Reflexo superior da bolha, que viaja junto com ela.
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
                    .height(1.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = 0.50f),
                                Color.Transparent
                            )
                        )
                    )
            )
        }

        // Ícones + rótulos por cima da bolha.
        Row(modifier = Modifier.fillMaxSize()) {
            NavTabs.forEachIndexed { index, tab ->
                val selected = pagerState.currentPage == index
                val iconScale by animateFloatAsState(
                    targetValue = if (selected) 1.12f else 1f,
                    animationSpec = spring(
                        stiffness = Spring.StiffnessMediumLow,
                        dampingRatio = Spring.DampingRatioMediumBouncy
                    ),
                    label = "navIconScale"
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Icon(
                            imageVector = if (selected) tab.filledIcon else tab.icon,
                            contentDescription = tab.label,
                            tint = if (selected) Color.White
                            else Color.White.copy(alpha = 0.55f),
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer {
                                    scaleX = iconScale
                                    scaleY = iconScale
                                }
                        )
                        Text(
                            text = tab.label,
                            fontSize = 10.sp,
                            fontWeight = if (selected) FontWeight.SemiBold
                            else FontWeight.Normal,
                            color = if (selected) Color.White
                            else Color.White.copy(alpha = 0.55f)
                        )
                    }
                }
            }
        }
    }
}
