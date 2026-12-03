package moe.antimony.hoshi.features.ocr

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import de.manhhao.hoshi.KanjiResult
import de.manhhao.hoshi.LookupResult
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.anki.AnkiScreenshotRequest
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.dictionary.DictionarySearchRepository
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.dictionary.lookupOptions
import moe.antimony.hoshi.features.reader.ReaderSelectionData

internal data class PhotoOcrUiState(
    val isRecognizing: Boolean = false,
    val imageBlocks: List<OcrTextBlock> = emptyList(),
    val errorMessage: String? = null,
    val dictionarySettings: DictionarySettings = DictionarySettings(),
    val audioSettings: AudioSettings = AudioSettings(),
    val dictionaryStyles: Map<String, String> = emptyMap(),
    val popups: List<LookupPopupItem> = emptyList(),
    val selection: OcrSelection? = null,
    val activeMatchCount: Int = 0,
    val activeMatchOffset: Int = 0,
    val croppedImagePath: String? = null,
)

@HiltViewModel
internal class PhotoOcrViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val ocrModelRepository: OcrModelRepository,
    private val dictionaryRepository: DictionarySearchRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    val engineMode: StateFlow<OcrEngineMode> = ocrModelRepository.engineMode
    val modelState: StateFlow<OcrModelState> = ocrModelRepository.modelState

    private val _uiState = MutableStateFlow(PhotoOcrUiState())
    val uiState: StateFlow<PhotoOcrUiState> = _uiState.asStateFlow()

    private var recognizeJob: Job? = null
    private var lookupJob: Job? = null

    init {
        ocrModelRepository.refreshState()
        viewModelScope.launch {
            withContext(ioDispatcher) {
                runCatching { dictionaryRepository.ensureLookupQueryReady() }
                val styles = runCatching { dictionaryRepository.dictionaryStyles() }.getOrDefault(emptyMap())
                _uiState.update { it.copy(dictionaryStyles = styles) }
            }
        }
        viewModelScope.launch {
            dictionaryRepository.dictionarySettings.collect { settings ->
                _uiState.update { it.copy(dictionarySettings = settings) }
            }
        }
        viewModelScope.launch {
            dictionaryRepository.audioSettings.collect { settings ->
                _uiState.update { it.copy(audioSettings = settings) }
            }
        }
    }

    fun setEngineMode(mode: OcrEngineMode) {
        ocrModelRepository.setEngineMode(mode)
    }

    fun downloadModels() {
        viewModelScope.launch {
            ocrModelRepository.downloadModels()
        }
    }

    fun clearPhotoState() {
        recognizeJob?.cancel()
        lookupJob?.cancel()
        _uiState.update {
            it.copy(
                isRecognizing = false,
                imageBlocks = emptyList(),
                errorMessage = null,
                popups = emptyList(),
                selection = null,
                activeMatchCount = 0,
                activeMatchOffset = 0,
                croppedImagePath = null,
            )
        }
    }

    fun recognizePhoto(
        bitmap: Bitmap,
        languageCode: String,
        noTextMessage: String,
        failedMessage: String,
    ) {
        recognizeJob?.cancel()
        lookupJob?.cancel()
        _uiState.update {
            it.copy(
                isRecognizing = true,
                imageBlocks = emptyList(),
                errorMessage = null,
                popups = emptyList(),
                selection = null,
                activeMatchCount = 0,
                activeMatchOffset = 0,
                croppedImagePath = null,
            )
        }
        recognizeJob = viewModelScope.launch {
            val language = resolveOcrLanguage(languageCode)
            runCatching {
                ocrModelRepository.recognize(bitmap, language)
            }.onSuccess { recognized ->
                _uiState.update {
                    it.copy(
                        isRecognizing = false,
                        imageBlocks = recognized,
                        errorMessage = if (recognized.isEmpty()) noTextMessage else null,
                    )
                }
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isRecognizing = false,
                        imageBlocks = emptyList(),
                        errorMessage = error.message?.takeIf { msg -> msg.isNotBlank() } ?: failedMessage,
                    )
                }
            }
        }
    }

    fun lookupTappedSelection(
        bitmap: Bitmap,
        selection: OcrSelection,
        readerSelection: ReaderSelectionData,
        options: LookupPopupOptions,
    ) {
        lookupJob?.cancel()
        val imageBlock = _uiState.value.imageBlocks.getOrNull(selection.blockIndex)
        lookupJob = viewModelScope.launch {
            val lookupResult = withContext(ioDispatcher) {
                val styles = _uiState.value.dictionaryStyles.ifEmpty {
                    runCatching { dictionaryRepository.dictionaryStyles() }.getOrDefault(emptyMap())
                }
                val settings = options.dictionarySettings.normalized()
                val created = createLookupPopupItem(
                    selection = readerSelection,
                    options = options,
                    dictionaryStyles = styles,
                    lookup = { query, maxResults, scanLength ->
                        dictionaryRepository.lookup(query, maxResults, scanLength, settings.lookupOptions())
                    },
                ) ?: return@withContext null
                val croppedFile = imageBlock?.let { block ->
                    saveCroppedBlockImage(context, bitmap, block)
                }
                val (popup, matchCount) = created
                val enrichedPopup = if (croppedFile != null) {
                    popup.copy(
                        state = popup.state.copy(
                            ankiContext = popup.state.ankiContext.copy(
                                screenshot = AnkiScreenshotRequest(localPath = croppedFile.absolutePath),
                            ),
                        ),
                    )
                } else {
                    popup
                }
                Triple(enrichedPopup, matchCount, croppedFile?.absolutePath to styles)
            }

            if (lookupResult == null) {
                _uiState.update {
                    it.copy(
                        popups = emptyList(),
                        selection = null,
                        activeMatchCount = 0,
                        activeMatchOffset = 0,
                        croppedImagePath = null,
                    )
                }
            } else {
                val (popup, matchCount, meta) = lookupResult
                val (croppedPath, styles) = meta
                _uiState.update {
                    it.copy(
                        dictionaryStyles = styles,
                        popups = listOf(popup),
                        selection = selection,
                        activeMatchCount = matchCount,
                        activeMatchOffset = 0,
                        croppedImagePath = croppedPath,
                    )
                }
            }
        }
    }

    fun createChildPopup(
        selection: ReaderSelectionData,
        options: LookupPopupOptions,
    ): Pair<LookupPopupItem, Int>? {
        val state = _uiState.value
        val styles = state.dictionaryStyles.ifEmpty {
            runCatching { dictionaryRepository.dictionaryStyles() }.getOrDefault(emptyMap())
        }
        val settings = options.dictionarySettings.normalized()
        val created = createLookupPopupItem(
            selection = selection,
            options = options,
            dictionaryStyles = styles,
            lookup = { query, maxResults, scanLength ->
                dictionaryRepository.lookup(query, maxResults, scanLength, settings.lookupOptions())
            },
        ) ?: return null
        val (popup, matchCount) = created
        val croppedPath = state.croppedImagePath
        val enriched = if (croppedPath != null) {
            popup.copy(
                state = popup.state.copy(
                    ankiContext = popup.state.ankiContext.copy(
                        screenshot = AnkiScreenshotRequest(localPath = croppedPath),
                    ),
                ),
            )
        } else {
            popup
        }
        return enriched to matchCount
    }

    fun setPopups(popups: List<LookupPopupItem>) {
        _uiState.update { state ->
            if (popups.isEmpty()) {
                state.copy(
                    popups = emptyList(),
                    selection = null,
                    activeMatchCount = 0,
                    activeMatchOffset = 0,
                )
            } else {
                state.copy(popups = popups)
            }
        }
    }

    fun dismissPopups() {
        setPopups(emptyList())
    }

    fun lookupRedirect(query: String): List<LookupResult> {
        val settings = _uiState.value.dictionarySettings.normalized()
        return runCatching {
            dictionaryRepository.lookup(query, settings.maxResults, settings.scanLength, settings.lookupOptions())
        }.getOrDefault(emptyList())
    }

    fun lookupKanji(kanji: String): KanjiResult = dictionaryRepository.lookupKanji(kanji)

    fun entryForPopup(popupId: String, index: Int): LookupResult? {
        if (index < 0) return null
        return _uiState.value.popups.firstOrNull { it.id == popupId }?.state?.results?.getOrNull(index)
    }

    override fun onCleared() {
        super.onCleared()
        recognizeJob?.cancel()
        lookupJob?.cancel()
    }
}
