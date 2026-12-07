package com.universaldownloader.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.universaldownloader.core.DownloadRepository
import com.universaldownloader.core.extractors.YtDlpEngine
import com.universaldownloader.core.model.DownloadItem
import com.universaldownloader.core.model.DownloadType
import com.universaldownloader.core.model.ExtractionResult
import com.universaldownloader.core.model.Platform
import com.universaldownloader.core.model.VideoInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed class AnalysisState {
    object Idle : AnalysisState()
    object Analyzing : AnalysisState()
    data class Ready(val info: VideoInfo) : AnalysisState()
    data class Error(
        val message: String,
        val needsLogin: Boolean = false,
        val platform: Platform = Platform.UNKNOWN,
        val canRetry: Boolean = false
    ) : AnalysisState()
}

data class UiState(
    val urlInput: String = "",
    val analysis: AnalysisState = AnalysisState.Idle,
    val selectedType: DownloadType = DownloadType.VIDEO,
    val selectedVideoQuality: String = "1080p",
    val selectedAudioBitrate: String = "192",
    val clipboardSuggestion: String? = null,
    val outputDirLabel: String? = null,
    val snackbarMessage: String? = null
)

/**
 * Single ViewModel for the home screen. The UI layer only talks to this class;
 * all real work lives in [DownloadRepository] (engine module).
 */
class MainViewModel(private val repository: DownloadRepository) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** Estado da preparação do extrator yt-dlp. Uma falha de inicialização
     *  NÃO vira banner na HomeScreen: o motor fica desabilitado e a tela
     *  mostra no máximo um aviso discreto de uma linha ("Modo direto
     *  ativo…"); o app segue pelos caminhos diretos + NewPipe. */
    val extractorState: StateFlow<YtDlpEngine.State> = repository.extractorStateFlow()

    val downloads: StateFlow<List<DownloadItem>> = repository.downloadsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Análise em andamento (cancelada quando o link muda). */
    private var analyzeJob: Job? = null

    /** Análise automática agendada após colar/digitar (debounce). */
    private var autoAnalyzeJob: Job? = null

    /** Link (como digitado) da última análise concluída ou em andamento. */
    private var analyzedInput: String? = null

    /** v1.0.5: "Baixar" tocado antes da análise terminar — baixa ao concluir. */
    private var downloadAfterAnalysis = false

    /**
     * v1.0.8: true quando o USUÁRIO tocou numa qualidade depois da análise
     * (→ o download passa `-f <ids>` ao yt-dlp). False = caminho rápido
     * (qualidade padrão, só o sorter `-S`).
     */
    private var qualityChosenByUser = false

    fun onUrlChange(url: String) {
        _uiState.value = _uiState.value.copy(urlInput = url)
        autoAnalyzeJob?.cancel()
        if (url.isBlank()) {
            analyzeJob?.cancel()
            analyzedInput = null
            downloadAfterAnalysis = false
            _uiState.value = _uiState.value.copy(analysis = AnalysisState.Idle)
            return
        }
        // v1.0.5: analisa sozinho ao colar um link — as qualidades (720p,
        // 1080p, 1440p, 4K) já aparecem e o "Baixar" baixa com um toque.
        val trimmed = url.trim()
        if (trimmed != analyzedInput && Regex("^https?://\\S+\\.\\S+").containsMatchIn(trimmed)) {
            autoAnalyzeJob = viewModelScope.launch {
                kotlinx.coroutines.delay(700)
                analyze()
            }
        }
    }

    /**
     * Botão "Baixar": se o link já foi analisado, baixa; se não, analisa e
     * baixa assim que a análise terminar (um toque só).
     */
    fun onDownloadClicked() {
        val state = _uiState.value
        val input = state.urlInput.trim()
        if (input.isBlank()) return
        if (state.analysis is AnalysisState.Ready && analyzedInput == input) {
            startDownload()
            return
        }
        downloadAfterAnalysis = true
        if (!(state.analysis is AnalysisState.Analyzing && analyzedInput == input)) analyze()
    }

    fun analyze() {
        val url = _uiState.value.urlInput.trim()
        if (url.isBlank()) return
        autoAnalyzeJob?.cancel()
        analyzeJob?.cancel()
        analyzedInput = url
        analyzeJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(analysis = AnalysisState.Analyzing)
            val result = try {
                repository.extract(url)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                ExtractionResult.Failure(
                    "Não foi possível analisar este link: ${t.message ?: t.javaClass.simpleName}",
                    canRetry = true
                )
            }
            // O link mudou enquanto analisava: descarta este resultado.
            if (_uiState.value.urlInput.trim() != url) return@launch
            when (result) {
                is ExtractionResult.Success -> {
                    val info = result.info
                    // v1.0.6: respeita a qualidade que o usuário já escolheu
                    // na tela (720p/1080p/1440p/4K) quando a fonte tem; senão
                    // cai para a maior disponível até a escolha dele — nunca
                    // volta sozinha para 1080p por cima da escolha dele.
                    val availableLabels = info.videoFormats.map { it.qualityLabel }.toSet()
                    val chosen = _uiState.value.selectedVideoQuality
                    val chosenHeight = chosen.removeSuffix("p").toIntOrNull() ?: 1080
                    val keptQuality = when {
                        chosen in availableLabels -> chosen
                        else -> info.videoFormats
                            .filter { it.height <= chosenHeight }
                            .maxByOrNull { it.height }?.qualityLabel
                            ?: defaultVideoQuality(info)
                    }
                    // v1.0.8: só vale como escolha explícita (→ `-f <ids>`)
                    // se a qualidade escolhida existe exatamente na fonte.
                    qualityChosenByUser = qualityChosenByUser && keptQuality == chosen
                    _uiState.value = _uiState.value.copy(
                        analysis = AnalysisState.Ready(info),
                        selectedVideoQuality = keptQuality,
                        clipboardSuggestion = null
                    )
                    if (downloadAfterAnalysis) {
                        downloadAfterAnalysis = false
                        startDownload()
                    }
                }
                is ExtractionResult.Failure -> {
                    downloadAfterAnalysis = false
                    _uiState.value = _uiState.value.copy(
                        analysis = AnalysisState.Error(
                            result.message,
                            result.needsLogin,
                            result.platform,
                            result.canRetry
                        )
                    )
                }
            }
        }
    }

    /** Re-analisa o link atual (botão "Tentar novamente" do cartão de erro). */
    fun retryAnalysis() {
        analyze()
    }

    /** Tenta preparar o extrator yt-dlp de novo após uma falha de inicialização.
     *  Não há UI que chame isto: o motor desabilitado não mostra banner nem
     *  botão "Tentar de novo" — isto é só uma válvula de escape programática. */
    fun retryExtractorInit() {
        viewModelScope.launch { repository.retryExtractorInit() }
    }

    /**
     * Chamado quando o usuário conclui o login de uma plataforma no
     * navegador integrado. Se a última análise falhou por exigir login
     * nessa plataforma, tenta de novo AUTOMATICAMENTE.
     * @return true quando disparou uma nova análise.
     */
    fun onLoginCompleted(platform: Platform): Boolean {
        val analysis = _uiState.value.analysis
        if (analysis is AnalysisState.Error && analysis.needsLogin &&
            (analysis.platform == Platform.UNKNOWN || analysis.platform == platform)
        ) {
            analyze()
            return true
        }
        return false
    }

    fun selectType(type: DownloadType) {
        _uiState.value = _uiState.value.copy(selectedType = type)
    }

    fun selectVideoQuality(quality: String) {
        qualityChosenByUser = true
        _uiState.value = _uiState.value.copy(selectedVideoQuality = quality)
    }

    fun selectAudioBitrate(kbps: String) {
        _uiState.value = _uiState.value.copy(selectedAudioBitrate = kbps)
    }

    fun startDownload() {
        val analysis = _uiState.value.analysis as? AnalysisState.Ready ?: return
        val state = _uiState.value
        viewModelScope.launch {
            // v1.0.5: nada aqui pode derrubar o app. Antes, qualquer exceção
            // (ex.: qualidade inexistente em chooseStreams, Room, WorkManager)
            // escapava do viewModelScope e fechava o aplicativo.
            try {
                val quality = if (state.selectedType == DownloadType.VIDEO) {
                    state.selectedVideoQuality
                } else {
                    state.selectedAudioBitrate
                }
                if (repository.isDuplicate(analysis.info.url, state.selectedType, quality)) {
                    _uiState.value = _uiState.value.copy(
                        snackbarMessage = "Esse download já está na lista."
                    )
                    return@launch
                }
                repository.startDownload(
                    analysis.info,
                    state.selectedType,
                    quality,
                    null,
                    explicitFormat = state.selectedType == DownloadType.VIDEO && qualityChosenByUser
                )
                _uiState.value = _uiState.value.copy(snackbarMessage = "Download iniciado.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                runCatching { android.util.Log.e("MainViewModel", "Falha ao iniciar o download.", t) }
                _uiState.value = _uiState.value.copy(
                    snackbarMessage = "Não foi possível iniciar o download: " +
                        (t.message ?: t.javaClass.simpleName)
                )
            }
        }
    }

    fun pauseDownload(id: String) = viewModelScope.launch { repository.pauseDownload(id) }
    fun resumeDownload(id: String) = viewModelScope.launch { repository.resumeDownload(id) }
    fun cancelDownload(id: String) = viewModelScope.launch { repository.cancelDownload(id) }
    fun deleteDownload(id: String) = viewModelScope.launch { repository.deleteDownload(id) }

    fun checkClipboard() {
        viewModelScope.launch {
            val link = repository.detectClipboardLink()
            if (link != null && _uiState.value.urlInput.isBlank()) {
                _uiState.value = _uiState.value.copy(clipboardSuggestion = link)
            }
        }
    }

    fun useClipboardSuggestion() {
        val link = _uiState.value.clipboardSuggestion ?: return
        _uiState.value = _uiState.value.copy(urlInput = link, clipboardSuggestion = null)
        analyze()
    }

    fun dismissClipboardSuggestion() {
        _uiState.value = _uiState.value.copy(clipboardSuggestion = null)
    }

    /**
     * Qualidade padrão: 1080p quando a fonte tem; senão a MAIOR disponível
     * (720p+ quando existir). Nunca escolhe uma qualidade baixa por padrão
     * se a fonte oferece uma melhor.
     */
    private fun defaultVideoQuality(info: VideoInfo): String {
        val formats = info.videoFormats
        return formats.firstOrNull { it.height == 1080 }?.qualityLabel
            ?: formats.filter { it.height in 720..1080 }.maxByOrNull { it.height }?.qualityLabel
            ?: formats.maxByOrNull { it.height }?.qualityLabel
            ?: "1080p"
    }

    fun clearSnackbar() {
        _uiState.value = _uiState.value.copy(snackbarMessage = null)
    }
}
