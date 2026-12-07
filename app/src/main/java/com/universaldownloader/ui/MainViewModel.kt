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
    val selectedVideoQuality: String = "720p",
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

    fun onUrlChange(url: String) {
        _uiState.value = _uiState.value.copy(urlInput = url)
        if (url.isBlank()) {
            _uiState.value = _uiState.value.copy(analysis = AnalysisState.Idle)
        }
    }

    fun analyze() {
        val url = _uiState.value.urlInput.trim()
        if (url.isBlank()) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(analysis = AnalysisState.Analyzing)
            when (val result = repository.extract(url)) {
                is ExtractionResult.Success -> {
                    val info = result.info
                    val defaultQuality = info.videoFormats
                        .map { it.qualityLabel }.firstOrNull { it == "720p" }
                        ?: info.videoFormats.firstOrNull()?.qualityLabel ?: "720p"
                    _uiState.value = _uiState.value.copy(
                        analysis = AnalysisState.Ready(info),
                        selectedVideoQuality = defaultQuality,
                        clipboardSuggestion = null
                    )
                }
                is ExtractionResult.Failure -> {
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
        _uiState.value = _uiState.value.copy(selectedVideoQuality = quality)
    }

    fun selectAudioBitrate(kbps: String) {
        _uiState.value = _uiState.value.copy(selectedAudioBitrate = kbps)
    }

    fun startDownload() {
        val analysis = _uiState.value.analysis as? AnalysisState.Ready ?: return
        val state = _uiState.value
        viewModelScope.launch {
            val quality = if (state.selectedType == DownloadType.VIDEO) state.selectedVideoQuality else state.selectedAudioBitrate
            if (repository.isDuplicate(analysis.info.url, state.selectedType, quality)) {
                _uiState.value = state.copy(snackbarMessage = "Esse download já existe no histórico.")
                return@launch
            }
            repository.startDownload(analysis.info, state.selectedType, quality, null)
            _uiState.value = state.copy(snackbarMessage = "Download iniciado.")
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

    fun clearSnackbar() {
        _uiState.value = _uiState.value.copy(snackbarMessage = null)
    }
}
