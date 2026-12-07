package com.universaldownloader.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.universaldownloader.ui.glass.GlassIconButton
import com.universaldownloader.core.model.SourceFolders
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import coil.compose.AsyncImage
import com.universaldownloader.core.DownloadRepository
import com.universaldownloader.core.extractors.YtDlpEngine
import com.universaldownloader.core.model.DownloadItem
import com.universaldownloader.core.model.DownloadStatus
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.VideoInfo
import com.universaldownloader.ui.glass.GlassChip
import com.universaldownloader.ui.glass.GlassSegmentedControl
import com.universaldownloader.ui.glass.GlassSurface
import com.universaldownloader.ui.glass.PillButton
import com.universaldownloader.ui.glass.SegmentOption
import com.universaldownloader.ui.theme.AccentSoft
import com.universaldownloader.ui.theme.ErrorSoft
import com.universaldownloader.ui.theme.SuccessSoft
import com.universaldownloader.ui.theme.TextPrimary
import com.universaldownloader.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import java.io.File

/**
 * Tela principal: colar link, escolher VÍDEO/ÁUDIO, qualidade (só a que a
 * fonte realmente tem), baixar, acompanhar o progresso e gerenciar o
 * histórico de downloads.
 *
 * Visual Liquid Glass: superfícies de vidro fosco, controle segmentado com
 * pílula única, pílula branca para a ação principal, tipografia leve.
 * A lógica é a mesma de antes — só a aparência mudou.
 */
@Composable
fun HomeScreen(
    viewModel: MainViewModel,
    repository: DownloadRepository,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()
    val downloads by viewModel.downloads.collectAsState()
    val extractorState by viewModel.extractorState.collectAsState()
    val outputDirUri by repository.outputDirFlow().collectAsState(initial = null)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.snackbarMessage) {
        uiState.snackbarMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearSnackbar()
        }
    }

    // Escolha da pasta de saída via SAF (Storage Access Framework).
    val pickOutputDir = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Permissão persistente negada: a pasta ainda pode ser usada nesta sessão.
            }
            scope.launch { repository.setOutputDir(uri.toString()) }
        }
    }

    val readyInfo = (uiState.analysis as? AnalysisState.Ready)?.info

    // Se o bitrate selecionado não existe na fonte, ajusta para o melhor disponível.
    LaunchedEffect(readyInfo, uiState.selectedType) {
        if (readyInfo != null && uiState.selectedType == DownloadType.AUDIO) {
            val available = availableAudioBitrates(readyInfo)
            if (available.isNotEmpty() &&
                uiState.selectedAudioBitrate !in available.map { it.toString() }
            ) {
                viewModel.selectAudioBitrate(available.max().toString())
            }
        }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = Color.Transparent
    ) { padding ->
        // v1.0.5 — TELA EM UMA SÓ VISTA. Antes tudo ficava numa coluna
        // rolável com espaçamentos grandes (cabeçalho de 2 linhas, campo,
        // segmento de 56dp, qualidade em 2 linhas, cartão de análise ENTRE
        // o botão e a pasta) e era preciso rolar para achar "Baixar".
        // Agora o topo é FIXO e compacto — campo de link, Vídeo/Áudio,
        // qualidades, Baixar e pasta de saída sempre visíveis — e só a
        // parte de baixo (análise, progresso e histórico) rola.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Cabeçalho de uma linha + estado do extrator (discreto).
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Universal Downloader",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                ExtractorStatusBadge(state = extractorState)
            }

            // Link detectado no clipboard — uma linha só.
            uiState.clipboardSuggestion?.let { link ->
                ClipboardBanner(
                    link = link,
                    onUse = { viewModel.useClipboardSuggestion() },
                    onDismiss = { viewModel.dismissClipboardSuggestion() }
                )
            }

            // Campo de link em vidro fosco (altura padrão de 1 linha).
            GlassSurface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                frosted = true,
                tint = Color.White.copy(alpha = 0.07f)
            ) {
                OutlinedTextField(
                    value = uiState.urlInput,
                    onValueChange = { viewModel.onUrlChange(it) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Cole o link aqui…", color = TextSecondary, fontSize = 15.sp) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                    leadingIcon = {
                        Icon(
                            Icons.Default.Link,
                            contentDescription = null,
                            tint = AccentSoft
                        )
                    },
                    trailingIcon = {
                        if (uiState.urlInput.isNotBlank()) {
                            IconButton(onClick = { viewModel.onUrlChange("") }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Limpar link",
                                    tint = Color.White.copy(alpha = 0.7f)
                                )
                            }
                        } else {
                            IconButton(onClick = { pasteFromClipboard(context)?.let { viewModel.onUrlChange(it) } }) {
                                Icon(
                                    Icons.Default.ContentPaste,
                                    contentDescription = "Colar link",
                                    tint = Color.White.copy(alpha = 0.7f)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onDone = { viewModel.analyze() }
                    ),
                    shape = RoundedCornerShape(18.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        cursorColor = AccentSoft
                    )
                )
            }

            // VÍDEO / ÁUDIO — controle segmentado compacto (pílula única).
            GlassSegmentedControl(
                options = listOf(
                    SegmentOption("Vídeo", Icons.Default.VideoLibrary),
                    SegmentOption("Áudio", Icons.Default.Audiotrack)
                ),
                selectedIndex = if (uiState.selectedType == DownloadType.VIDEO) 0 else 1,
                onSelect = {
                    viewModel.selectType(
                        if (it == 0) DownloadType.VIDEO else DownloadType.AUDIO
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                height = 46.dp
            )

            // Qualidades numa linha só (só as que a fonte realmente tem).
            QualitySection(
                uiState = uiState,
                info = readyInfo,
                analyzing = uiState.analysis is AnalysisState.Analyzing,
                onSelectVideoQuality = { viewModel.selectVideoQuality(it) },
                onSelectAudioBitrate = { viewModel.selectAudioBitrate(it) }
            )

            // Botão BAIXAR: pílula branca. Um toque: analisa (se preciso) e baixa.
            val analyzing = uiState.analysis is AnalysisState.Analyzing
            val urlBlank = uiState.urlInput.isBlank()
            val buttonText = when {
                analyzing -> "Analisando…"
                readyInfo != null && uiState.selectedType == DownloadType.VIDEO ->
                    "Baixar • ${qualityDisplayName(uiState.selectedVideoQuality)}"
                readyInfo != null -> "Baixar • MP3 ${uiState.selectedAudioBitrate} kbps"
                else -> "Baixar"
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (urlBlank) 0.45f else 1f),
                contentAlignment = Alignment.Center
            ) {
                PillButton(
                    text = buttonText,
                    icon = if (analyzing) null else Icons.Default.Download,
                    enabled = !urlBlank && !analyzing,
                    onClick = { viewModel.onDownloadClicked() },
                    modifier = Modifier.fillMaxWidth()
                )
                if (analyzing) {
                    CircularProgressIndicator(
                        color = Color(0xFF0A0D13),
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 20.dp)
                            .size(18.dp),
                        strokeWidth = 2.5.dp
                    )
                }
            }

            // Pasta de saída — uma linha compacta, sempre visível.
            OutputDirRow(
                outputDirUri = outputDirUri,
                onPick = { pickOutputDir.launch(null) },
                onReset = { scope.launch { repository.setOutputDir(null) } }
            )

            // Parte de baixo ROLÁVEL: análise, downloads ativos e histórico.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (val analysis = uiState.analysis) {
                    is AnalysisState.Ready -> VideoPreviewCard(info = analysis.info)
                    is AnalysisState.Error -> ErrorCard(
                        message = analysis.message,
                        canRetry = analysis.canRetry,
                        onRetry = { viewModel.retryAnalysis() }
                    )
                    else -> Unit
                }

                // Downloads em andamento
                val active = downloads.filter {
                    it.status == DownloadStatus.DOWNLOADING ||
                        it.status == DownloadStatus.QUEUED ||
                        it.status == DownloadStatus.PAUSED
                }
                if (active.isNotEmpty()) {
                    Text(
                        text = "Baixando agora",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                    active.forEach { item ->
                        DownloadRow(item = item, viewModel = viewModel, showProgress = true)
                    }
                }

                // Downloads recentes (sem repetir os que estão em andamento)
                RecentDownloadsSection(
                    downloads = downloads.filter { it !in active },
                    viewModel = viewModel
                )
            }
        }
    }
}

/** Lê um link da área de transferência (botão "Colar" do campo). */
private fun pasteFromClipboard(context: Context): String? = runCatching {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
        ?.let { text -> Regex("https?://\\S+").find(text)?.value ?: text }
        ?.takeIf { it.isNotBlank() }
}.getOrNull()

/** Banner compacto (uma linha) "Link copiado" com Usar / fechar. */
@Composable
private fun ClipboardBanner(
    link: String,
    onUse: () -> Unit,
    onDismiss: () -> Unit
) {
    GlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        frosted = false,
        tint = AccentSoft.copy(alpha = 0.10f)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                Icons.Default.ContentPaste,
                contentDescription = null,
                tint = AccentSoft,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = link,
                color = TextSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onUse) { Text("Usar", color = TextPrimary, fontWeight = FontWeight.SemiBold) }
            IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Descartar",
                    tint = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** Chips de qualidade numa única linha — nunca acima do que a fonte oferece. */
@Composable
private fun QualitySection(
    uiState: UiState,
    info: VideoInfo?,
    analyzing: Boolean,
    onSelectVideoQuality: (String) -> Unit,
    onSelectAudioBitrate: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Qualidade",
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary,
            fontSize = 14.sp
        )
        if (info == null) {
            if (analyzing) {
                Text(
                    text = "Buscando qualidades…",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            } else Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // v1.0.6: dá para escolher a qualidade ANTES de colar o
                // link — antes só aparecia um texto ("720p • 1080p…") e os
                // chips só existiam depois da análise. A análise mantém a
                // escolha quando a fonte tem; senão usa a maior disponível
                // até a escolha.
                if (uiState.selectedType == DownloadType.VIDEO) {
                    listOf("720p", "1080p", "1440p", "2160p").forEach { quality ->
                        GlassChip(
                            label = qualityDisplayName(quality),
                            selected = uiState.selectedVideoQuality == quality,
                            onClick = { onSelectVideoQuality(quality) },
                            compact = true
                        )
                    }
                } else {
                    listOf("128", "192", "320").forEach { kbps ->
                        GlassChip(
                            label = "$kbps kbps",
                            selected = uiState.selectedAudioBitrate == kbps,
                            onClick = { onSelectAudioBitrate(kbps) },
                            compact = true
                        )
                    }
                }
            }
        } else Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (uiState.selectedType == DownloadType.VIDEO) {
                info.videoFormats
                    .map { it.qualityLabel }
                    .distinct()
                    .sortedByDescending { qualityHeight(it) }
                    .forEach { quality ->
                        GlassChip(
                            label = qualityDisplayName(quality),
                            selected = uiState.selectedVideoQuality == quality,
                            onClick = { onSelectVideoQuality(quality) },
                            compact = true
                        )
                    }
            } else {
                availableAudioBitrates(info).sortedDescending().forEach { kbps ->
                    GlassChip(
                        label = "$kbps kbps",
                        selected = uiState.selectedAudioBitrate == kbps.toString(),
                        onClick = { onSelectAudioBitrate(kbps.toString()) },
                        compact = true
                    )
                }
            }
        }
    }
}

/** Miniatura + título + autor + plataforma + duração do vídeo analisado. */
@Composable
private fun VideoPreviewCard(info: VideoInfo) {
    GlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        frosted = true,
        tint = Color.White.copy(alpha = 0.06f)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AsyncImage(
                model = info.thumbnailUrl,
                contentDescription = "Miniatura do vídeo",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(width = 120.dp, height = 68.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black)
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = info.title,
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${info.author} • ${info.platform.displayName}",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = formatDuration(info.durationSeconds),
                    color = TextSecondary,
                    fontSize = 13.sp
                )
            }
        }
    }
}

/** Erro da análise, com "Tentar novamente" quando vale a pena (v1.0.10: sem atalho de conta — o app não tem contas). */
@Composable
private fun ErrorCard(
    message: String,
    canRetry: Boolean,
    onRetry: () -> Unit
) {
    GlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        frosted = false,
        tint = ErrorSoft.copy(alpha = 0.10f)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Error, contentDescription = null, tint = ErrorSoft)
                Text(
                    text = "Não foi possível analisar o link",
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
            Text(text = message, color = TextPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canRetry) {
                    PillButton(text = "Tentar novamente", onClick = onRetry, small = true)
                }
            }
        }
    }
}

/**
 * Estado do extrator yt-dlp como um selo pequeno ao lado do título
 * (v1.0.5: antes era uma linha inteira que empurrava o resto da tela).
 * - Inicializando: giro + "Preparando".
 * - Desabilitado: "Modo direto" (o app segue pelos caminhos diretos).
 * - Pronto / nunca iniciado: nada.
 */
@Composable
private fun ExtractorStatusBadge(state: YtDlpEngine.State) {
    when (state) {
        is YtDlpEngine.State.Initializing -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    color = AccentSoft,
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp
                )
                Text(
                    text = "Preparando",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 6.dp)
                )
            }
        }
        is YtDlpEngine.State.Disabled -> {
            Text(text = "Modo direto", color = TextSecondary, fontSize = 12.sp)
        }
        else -> Unit
    }
}

/** Pasta de saída atual (uma linha compacta) + escolha de outra pasta via SAF. */
@Composable
private fun OutputDirRow(
    outputDirUri: String?,
    onPick: () -> Unit,
    onReset: () -> Unit
) {
    val context = LocalContext.current
    val label = outputDirUri?.let { uriString ->
        runCatching {
            DocumentFile.fromTreeUri(context, Uri.parse(uriString))?.name
        }.getOrNull() ?: uriString
    } ?: "Download/UniversalDownloader"
    GlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        frosted = false,
        tint = Color.White.copy(alpha = 0.06f)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                Icons.Default.FolderOpen,
                contentDescription = null,
                tint = AccentSoft,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "Salvar em: $label",
                color = TextSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (outputDirUri != null) {
                TextButton(onClick = onReset) { Text("Padrão", color = TextPrimary, fontSize = 13.sp) }
            }
            TextButton(onClick = onPick) {
                Text("Alterar", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }
        }
    }
}

private enum class RecentFilter { ALL, VIDEO, AUDIO }

/**
 * Lista de downloads recentes, com filtro Todos / Vídeos / Áudios.
 *
 * v1.0.11: "Todos" mostra PASTAS por plataforma de origem (YouTube,
 * Facebook, X, …, ou o domínio do site), cada uma com a contagem
 * ("YouTube • 12 vídeos"); tocar numa pasta abre os vídeos dela. As pastas
 * vêm de [SourceFolders.groupVideos], derivadas do link de origem salvo no
 * Room (sobrevivem ao reinício, incluem downloads antigos). Só vídeos vão
 * para as pastas. "Vídeos" e "Áudios" não mudaram.
 *
 * A pasta fecha pela seta na tela (ou trocando de filtro). O botão voltar
 * do sistema NÃO foi ligado a isso de propósito: o comportamento de
 * voltar/PiP da v1.0.9 continua exatamente igual.
 */
@Composable
private fun RecentDownloadsSection(
    downloads: List<DownloadItem>,
    viewModel: MainViewModel
) {
    var filter by remember { mutableStateOf(RecentFilter.ALL) }
    var openFolder by rememberSaveable { mutableStateOf<String?>(null) }
    Text(
        text = "Downloads recentes",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = TextPrimary
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GlassChip(
            label = "Todos",
            selected = filter == RecentFilter.ALL,
            onClick = { filter = RecentFilter.ALL; openFolder = null }
        )
        GlassChip(
            label = "Vídeos",
            selected = filter == RecentFilter.VIDEO,
            onClick = { filter = RecentFilter.VIDEO; openFolder = null }
        )
        GlassChip(
            label = "Áudios",
            selected = filter == RecentFilter.AUDIO,
            onClick = { filter = RecentFilter.AUDIO; openFolder = null }
        )
    }
    if (filter == RecentFilter.ALL) {
        val folders = SourceFolders.groupVideos(downloads)
        val folder = folders.firstOrNull { it.name == openFolder }
        when {
            folder != null -> {
                FolderHeader(folder = folder, onBack = { openFolder = null })
                folder.items.forEach { item ->
                    DownloadRow(item = item, viewModel = viewModel, showProgress = false)
                }
            }
            folders.isEmpty() -> Text(
                text = "Nenhum vídeo ainda. Cole um link acima para começar.",
                color = TextSecondary
            )
            else -> folders.forEach { f ->
                FolderRow(folder = f, onClick = { openFolder = f.name })
            }
        }
    } else {
        val visible = when (filter) {
            RecentFilter.ALL -> downloads
            RecentFilter.VIDEO -> downloads.filter { it.type == DownloadType.VIDEO }
            RecentFilter.AUDIO -> downloads.filter { it.type == DownloadType.AUDIO }
        }
        if (visible.isEmpty()) {
            Text(
                text = "Nenhum download ainda. Cole um link acima para começar.",
                color = TextSecondary
            )
        } else {
            visible.forEach { item ->
                DownloadRow(item = item, viewModel = viewModel, showProgress = false)
            }
        }
    }
}

/** v1.0.11: uma pasta de plataforma no "Todos" (nome • contagem). */
@Composable
private fun FolderRow(folder: SourceFolders.Folder, onClick: () -> Unit) {
    GlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        frosted = false,
        tint = Color.White.copy(alpha = 0.05f),
        pressable = true,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Folder, contentDescription = null, tint = Color.White.copy(alpha = 0.85f))
            Text(
                text = SourceFolders.title(folder),
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(Icons.Default.ChevronRight, contentDescription = "Abrir", tint = TextSecondary)
        }
    }
}

/** v1.0.11: cabeçalho da pasta aberta, com a seta para voltar às pastas. */
@Composable
private fun FolderHeader(folder: SourceFolders.Folder, onBack: () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GlassIconButton(
            icon = Icons.Default.ChevronLeft,
            contentDescription = "Voltar às pastas",
            onClick = onBack
        )
        Text(
            text = SourceFolders.title(folder),
            color = TextPrimary,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Uma linha do histórico: miniatura, nome, tamanho/status e ações reais. */
@Composable
private fun DownloadRow(
    item: DownloadItem,
    viewModel: MainViewModel,
    showProgress: Boolean
) {
    val context = LocalContext.current
    val active = item.status == DownloadStatus.DOWNLOADING ||
        item.status == DownloadStatus.QUEUED ||
        item.status == DownloadStatus.PAUSED
    GlassSurface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        frosted = false,
        tint = Color.White.copy(alpha = 0.05f)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (item.thumbnailUrl != null) {
                    AsyncImage(
                        model = item.thumbnailUrl,
                        contentDescription = "Miniatura",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(72.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.Black)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.07f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (item.type == DownloadType.VIDEO) Icons.Default.VideoLibrary else Icons.Default.MusicNote,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.8f)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${item.qualityLabel} • ${statusText(item)}",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                    if (item.totalBytes > 0) {
                        Text(
                            text = "${formatBytes(item.downloadedBytes)} de ${formatBytes(item.totalBytes)}",
                            color = TextSecondary,
                            fontSize = 13.sp
                        )
                    } else if (item.downloadedBytes > 0) {
                        // Sem Content-Length não há total: mostra os bytes
                        // que já chegaram, nunca um "0%" parado.
                        Text(
                            text = "${formatBytes(item.downloadedBytes)} baixados",
                            color = TextSecondary,
                            fontSize = 13.sp
                        )
                    }
                }
                if (item.status == DownloadStatus.COMPLETED) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "Concluído",
                        tint = SuccessSoft
                    )
                }
            }
            if (active || showProgress) {
                // v1.0.5: sem total (rota do yt-dlp) mas com % conhecido,
                // mostra a barra com o % — antes ficava "0 B baixados".
                val unknownTotal = item.totalBytes <= 0 && item.progress <= 0
                if (unknownTotal && item.status == DownloadStatus.DOWNLOADING) {
                    // Sem Content-Length não há %: barra indeterminada e
                    // bytes baixados, nunca "0% baixado" parado.
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = AccentSoft,
                        trackColor = Color.White.copy(alpha = 0.08f)
                    )
                    Text(
                        text = "${formatBytes(item.downloadedBytes)} baixados",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { (item.progress.coerceIn(0, 100)) / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = AccentSoft,
                        trackColor = Color.White.copy(alpha = 0.08f)
                    )
                    Text(
                        text = "${item.progress}% baixado",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (item.status == DownloadStatus.COMPLETED) {
                    IconButton(onClick = { openDownloadedFile(context, item) }) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = "Abrir / reproduzir",
                            tint = AccentSoft
                        )
                    }
                }
                when (item.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                        IconButton(onClick = { viewModel.pauseDownload(item.id) }) {
                            Icon(
                                Icons.Default.Pause,
                                contentDescription = "Pausar",
                                tint = Color.White.copy(alpha = 0.8f)
                            )
                        }
                        IconButton(onClick = { viewModel.cancelDownload(item.id) }) {
                            Icon(
                                Icons.Default.Cancel,
                                contentDescription = "Cancelar",
                                tint = Color.White.copy(alpha = 0.8f)
                            )
                        }
                    }
                    DownloadStatus.PAUSED -> {
                        IconButton(onClick = { viewModel.resumeDownload(item.id) }) {
                            Icon(
                                Icons.Default.PlayArrow,
                                contentDescription = "Continuar",
                                tint = AccentSoft
                            )
                        }
                        IconButton(onClick = { viewModel.cancelDownload(item.id) }) {
                            Icon(
                                Icons.Default.Cancel,
                                contentDescription = "Cancelar",
                                tint = Color.White.copy(alpha = 0.8f)
                            )
                        }
                    }
                    else -> Unit
                }
                IconButton(onClick = { viewModel.deleteDownload(item.id) }) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Excluir",
                        tint = ErrorSoft
                    )
                }
            }
        }
    }
}

/** Abre o arquivo baixado com o app padrão (FileProvider + Intent). */
private fun openDownloadedFile(context: Context, item: DownloadItem) {
    val path = item.filePath
    if (path.isNullOrBlank()) {
        Toast.makeText(context, "Arquivo não encontrado.", Toast.LENGTH_SHORT).show()
        return
    }
    val mime = if (item.type == DownloadType.VIDEO) "video/*" else "audio/*"
    // v1.0.5: o arquivo salvo é uma URI content:// (MediaStore/SAF) — antes
    // era tratado como caminho de arquivo e o "Abrir" sempre dizia
    // "Arquivo não encontrado".
    val uri = if (path.startsWith("content://")) {
        Uri.parse(path)
    } else {
        val file = File(path)
        if (!file.exists()) {
            Toast.makeText(context, "Arquivo não encontrado no aparelho.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (_: IllegalArgumentException) {
            Toast.makeText(context, "Não foi possível abrir o arquivo.", Toast.LENGTH_SHORT).show()
            return
        }
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Nenhum app para abrir este arquivo.", Toast.LENGTH_SHORT).show()
    }
}

/** Bitrates de áudio oferecidos: 128/192/320, limitados ao máximo da fonte. */
private fun availableAudioBitrates(info: VideoInfo): List<Int> {
    val max = info.audioFormats.maxOfOrNull { it.bitrateKbps } ?: return listOf(128)
    if (max < 128) return listOf(max)
    return listOf(128, 192, 320).filter { it <= max }
}

/** Altura em pixels de um rótulo como "720p" (0 se não der para ler). */
private fun qualityHeight(label: String): Int =
    label.removeSuffix("p").toIntOrNull() ?: 0

/** Nome amigável da qualidade, sem inventar nada acima da fonte. */
private fun qualityDisplayName(label: String): String = when (label) {
    "720p" -> "720p HD"
    "1080p" -> "1080p Full HD"
    "1440p" -> "1440p QHD"
    "2160p" -> "2160p 4K"
    "4320p" -> "4320p 8K"
    "HD" -> "HD (melhor)"
    else -> label
}

private fun statusText(item: DownloadItem): String = when (item.status) {
    DownloadStatus.QUEUED -> "Na fila"
    DownloadStatus.DOWNLOADING -> if (item.totalBytes <= 0 && item.progress <= 0) {
        // Sem Content-Length não há %: mostra os bytes que já chegaram.
        if (item.downloadedBytes > 0) "Baixando • ${formatBytes(item.downloadedBytes)} baixados"
        else "Baixando…"
    } else {
        "Baixando ${item.progress}%"
    }
    DownloadStatus.PAUSED -> "Pausado"
    DownloadStatus.COMPLETED -> "Concluído"
    DownloadStatus.FAILED -> "Falha: ${item.errorMessage ?: "erro desconhecido"}"
    DownloadStatus.CANCELLED -> "Cancelado"
}

private fun formatDuration(seconds: Long): String {
    if (seconds <= 0) return "—"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    return "%.2f GB".format(mb / 1024.0)
}
