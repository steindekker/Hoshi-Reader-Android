package moe.antimony.hoshi.features.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.manhhao.hoshi.KanjiResult
import de.manhhao.hoshi.LookupResult
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.R
import moe.antimony.hoshi.di.IoDispatcher
import moe.antimony.hoshi.features.anki.AnkiLiveCueRef
import moe.antimony.hoshi.features.anki.AnkiMiningContext
import moe.antimony.hoshi.features.anki.AnkiScreenshotRequest
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.dictionary.DictionarySearchRepository
import moe.antimony.hoshi.features.dictionary.DictionarySettings
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.LookupPopupOptions
import moe.antimony.hoshi.features.dictionary.createLookupPopupItem
import moe.antimony.hoshi.features.dictionary.lookupOptions
import moe.antimony.hoshi.features.ocr.OcrSelection
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.ui.UiText

internal const val LiveRootPopupIdPrefix = "live-root-"

internal fun liveRootPopupId(sessionKey: String, cueId: Long): String =
    "$LiveRootPopupIdPrefix${sessionKey.hashCode().toUInt()}-$cueId"

internal fun isLiveRootPopupId(popupId: String): Boolean = popupId.startsWith(LiveRootPopupIdPrefix)

/** Root lookup state for the focused cue (embedded results under the tappable sentence). */
internal data class LiveLookupState(
    val results: List<LookupResult> = emptyList(),
    val sentenceOffset: Int? = null,
    val backCount: Int = 0,
    val forwardCount: Int = 0,
    /** Recursive popups opened from the root results. */
    val popups: List<LookupPopupItem> = emptyList(),
    val clearSelectionSignal: Int = 0,
) {
    val isActive: Boolean get() = results.isNotEmpty() || popups.isNotEmpty()
}

internal sealed interface LivePreviewState {
    data object Idle : LivePreviewState

    data object Loading : LivePreviewState

    data class Ready(val path: String) : LivePreviewState

    data object Failed : LivePreviewState
}

internal sealed interface LiveOcrImageState {
    data object Idle : LiveOcrImageState

    data class Loading(val cueRef: AnkiLiveCueRef) : LiveOcrImageState

    data class Ready(val cueRef: AnkiLiveCueRef, val path: String) : LiveOcrImageState

    data class Failed(val cueRef: AnkiLiveCueRef, val message: UiText) : LiveOcrImageState
}

internal data class LiveUiState(
    val settings: LiveSettings = LiveSettings(),
    val hosts: List<LiveHostState> = emptyList(),
    /** All sessions across hosts, most recently active first. */
    val sessions: List<LiveSessionState> = emptyList(),
    val activeSession: LiveSessionState? = null,
    /** The user picked [activeSession] instead of following the most recent one. */
    val sessionPinned: Boolean = false,
    val playingCueId: Long? = null,
    val focus: LiveFocus = LiveFocus(),
    val lookup: LiveLookupState = LiveLookupState(),
    val ocrImage: LiveOcrImageState = LiveOcrImageState.Idle,
    val ocrImagePaths: Map<AnkiLiveCueRef, String> = emptyMap(),
    val ocrSelection: OcrSelection? = null,
    val ocrActiveMatchCount: Int = 0,
    val dictionaryStyles: Map<String, String> = emptyMap(),
    val dictionarySettings: DictionarySettings = DictionarySettings(),
    val audioSettings: AudioSettings = AudioSettings(),
    val preview: LivePreviewState = LivePreviewState.Idle,
    val message: UiText? = null,
) {
    val focusedCue: LiveCue? get() = focus.cueId?.let { id -> activeSession?.cues?.firstOrNull { it.id == id } }
    val focusedCueRef: AnkiLiveCueRef?
        get() = activeSession?.let { session ->
            focusedCue?.let { cue -> AnkiLiveCueRef(session.hostId, session.info.id, session.info.trackId, cue.id) }
        }
    val showBackToPlaying: Boolean get() = playingCueId != null && focusedCue != null && focusedCue?.id != playingCueId
    val rootPopupId: String? get() = activeSession?.let { session -> focusedCue?.let { liveRootPopupId(session.key, it.id) } }
    val canControl: Boolean get() = activeSession?.info?.has(LiveCapability.Control) == true
    val isPlaying: Boolean get() = activeSession?.playback?.paused == false

    fun hostName(hostId: String): String =
        hosts.firstOrNull { it.host.id == hostId }?.displayName ?: settings.host(hostId)?.displayName.orEmpty()
}

private data class LiveLocalState(
    val pinnedSessionKey: String? = null,
    val playingCueId: Long? = null,
    val focus: LiveFocus = LiveFocus(),
    val lookup: LiveLookupState = LiveLookupState(),
    val ocrImage: LiveOcrImageState = LiveOcrImageState.Idle,
    val ocrImagePaths: Map<AnkiLiveCueRef, String> = emptyMap(),
    val ocrSelection: OcrSelection? = null,
    val ocrActiveMatchCount: Int = 0,
    val dictionaryStyles: Map<String, String> = emptyMap(),
    val dictionarySettings: DictionarySettings = DictionarySettings(),
    val audioSettings: AudioSettings = AudioSettings(),
    val preview: LivePreviewState = LivePreviewState.Idle,
    /** Snackbar queue; consecutive duplicates are collapsed so the head always changes on consume. */
    val messages: List<UiText> = emptyList(),
)

@HiltViewModel
internal class LiveViewModel internal constructor(
    private val repository: LiveRepository,
    private val lookupRepository: DictionarySearchRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val injectedScope: CoroutineScope?,
    private val clock: LiveClock,
) : ViewModel() {
    @Inject
    constructor(
        repository: LiveRepository,
        lookupRepository: DictionarySearchRepository,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(repository, lookupRepository, ioDispatcher, null, LiveClock.System)

    private val scope: CoroutineScope
        get() = injectedScope ?: viewModelScope

    private val local = MutableStateFlow(LiveLocalState())
    private val ticks = MutableStateFlow(0L)
    private var observedProfileId: String? = null
    private var previewJob: Job? = null
    private var ocrImageJob: Job? = null
    private val inFlightThumbnails = mutableSetOf<AnkiLiveCueRef>()

    init {
        collectSettings()
    }

    /** Collecting this (while the Live tab is visible) is what keeps the bridge connections open. */
    val uiState: StateFlow<LiveUiState> = channelFlow {
        // Playback is extrapolated locally, so the playing cue is re-evaluated a few times a second.
        launch {
            while (true) {
                delay(TickMillis)
                ticks.value = clock.elapsedMillis()
            }
        }
        launch { combine(repository.state, ticks) { remote, _ -> remote }.collect(::reconcile) }
        combine(repository.state, local) { remote, local -> buildState(remote, local) }.collect { send(it) }
    }.stateIn(scope, SharingStarted.WhileSubscribed(LiveRepository.StopTimeoutMillis), LiveUiState())

    private fun buildState(remote: LiveState, local: LiveLocalState): LiveUiState {
        val sessions = remote.sessions.sortedByDescending { it.activityAt }
        val active = liveActiveSession(sessions, local.pinnedSessionKey)
        return LiveUiState(
            settings = remote.settings,
            hosts = remote.hosts,
            sessions = sessions,
            activeSession = active,
            sessionPinned = local.pinnedSessionKey != null && active?.key == local.pinnedSessionKey,
            playingCueId = local.playingCueId,
            focus = local.focus,
            lookup = local.lookup,
            ocrImage = local.ocrImage,
            ocrImagePaths = local.ocrImagePaths,
            ocrSelection = local.ocrSelection,
            ocrActiveMatchCount = local.ocrActiveMatchCount,
            dictionaryStyles = local.dictionaryStyles,
            dictionarySettings = local.dictionarySettings,
            audioSettings = local.audioSettings,
            preview = local.preview,
            message = local.messages.firstOrNull(),
        )
    }

    private fun collectSettings() {
        scope.launch {
            withContext(ioDispatcher) { runCatching { lookupRepository.ensureLookupQueryReady() } }
        }
        scope.launch {
            lookupRepository.dictionarySettings.collect { settings ->
                local.update { it.copy(dictionarySettings = settings) }
            }
        }
        scope.launch {
            lookupRepository.audioSettings.collect { settings ->
                local.update { it.copy(audioSettings = settings) }
            }
        }
    }

    private fun activeSession(remote: LiveState = repository.state.value, state: LiveLocalState = local.value): LiveSessionState? =
        liveActiveSession(remote.sessions, state.pinnedSessionKey)

    private fun reconcile(remote: LiveState) {
        local.update { state ->
            val session = activeSession(remote, state)
            val playing = livePlayingCueId(session, clock.elapsedMillis())
            state.withFocus(state.focus.reconcile(session, playing, state.lookup.isActive)).copy(playingCueId = playing)
        }
    }

    /** A different focused cue (or session) starts a fresh lookup. */
    private fun LiveLocalState.withFocus(next: LiveFocus): LiveLocalState =
        if (next.cueId == focus.cueId && next.sessionKey == focus.sessionKey) {
            copy(focus = next)
        } else {
            copy(
                focus = next,
                lookup = LiveLookupState(),
                ocrSelection = null,
                ocrActiveMatchCount = 0,
            )
        }

    fun selectSession(sessionKey: String?) {
        local.update { it.copy(pinnedSessionKey = sessionKey) }
        reconcile(repository.state.value)
    }

    fun focusCue(cueId: Long) {
        local.update { state ->
            state.withFocus(state.focus.select(cueId, state.playingCueId)).copy(lookup = LiveLookupState())
        }
    }

    fun backToPlaying() {
        local.update { state ->
            state.withFocus(state.focus.backToPlaying(state.playingCueId)).copy(lookup = LiveLookupState())
        }
    }

    fun retryConnection() = repository.retryNow()

    fun togglePlayback() {
        val session = activeSession() ?: return
        if (!session.info.has(LiveCapability.Control)) return
        val action = if (session.playback?.paused == false) "pause" else "play"
        sendControl(session.key, action, null)
    }

    /** Long-press on a transcript timestamp: seek the player to the cue. */
    fun seekToCue(cueId: Long) {
        val session = activeSession() ?: return
        if (!session.info.has(LiveCapability.Control)) return
        val start = session.cues.firstOrNull { it.id == cueId }?.startMs ?: return
        sendControl(session.key, "seek", start)
    }

    private fun sendControl(sessionKey: String, action: String, positionMs: Long?) {
        scope.launch {
            val result = repository.control(sessionKey, action, positionMs)
            if (result is LiveCommandResult.Failure) showMessage(result.message)
        }
    }

    /** Opening a lookup pauses a playing, controllable session (setting, default on). */
    private fun autoPause() {
        val session = activeSession() ?: return
        if (!repository.state.value.settings.autoPause) return
        if (!session.info.has(LiveCapability.Control) || session.playback?.paused != false) return
        sendControl(session.key, "pause", null)
    }

    fun onEffectiveProfileChanged(profileId: String) {
        val previous = observedProfileId
        observedProfileId = profileId
        if (previous == null || previous == profileId) return
        local.update { it.copy(lookup = LiveLookupState(), dictionaryStyles = emptyMap()) }
        scope.launch {
            withContext(ioDispatcher) { runCatching { lookupRepository.ensureLookupQueryReady() } }
        }
    }

    private fun focusedCue(): LiveCue? {
        val id = local.value.focus.cueId ?: return null
        return activeSession()?.cues?.firstOrNull { it.id == id }
    }

    /** Looks up a suffix of the focused cue from a source-text tap. */
    fun lookupRootRedirect(query: String): List<LookupResult> {
        val cue = focusedCue() ?: return emptyList()
        if (query.isBlank()) return emptyList()
        val settings = local.value.dictionarySettings.normalized()
        val results = runCatching {
            lookupRepository.lookup(query, settings.maxResults, settings.scanLength, settings.lookupOptions())
        }.getOrElse { return emptyList() }
        if (results.isNotEmpty()) {
            val styles = local.value.dictionaryStyles.ifEmpty {
                runCatching { lookupRepository.dictionaryStyles() }.getOrDefault(emptyMap())
            }
            local.update { state ->
                state.copy(
                    dictionaryStyles = styles,
                    lookup = state.lookup.copy(
                        results = results,
                        sentenceOffset = if (cue.text.endsWith(query)) cue.text.length - query.length else null,
                        popups = emptyList(),
                        backCount = state.lookup.backCount + 1,
                        forwardCount = 0,
                    ),
                )
            }
            autoPause()
        }
        return results
    }

    fun lookupRedirect(query: String): List<LookupResult> {
        val settings = local.value.dictionarySettings.normalized()
        return runCatching {
            lookupRepository.lookup(query, settings.maxResults, settings.scanLength, settings.lookupOptions())
        }.getOrDefault(emptyList())
    }

    fun lookupKanji(kanji: String): KanjiResult = lookupRepository.lookupKanji(kanji)

    fun recordRootRedirected() {
        updateLookup { it.copy(backCount = it.backCount + 1, forwardCount = 0) }
    }

    fun navigateRootBack() {
        updateLookup {
            if (it.backCount <= 0) it else it.copy(backCount = it.backCount - 1, forwardCount = it.forwardCount + 1)
        }
    }

    fun navigateRootForward() {
        updateLookup {
            if (it.forwardCount <= 0) it else it.copy(backCount = it.backCount + 1, forwardCount = it.forwardCount - 1)
        }
    }

    fun restoreRootPopupHistory(backCount: Int, forwardCount: Int) {
        updateLookup { it.copy(backCount = backCount, forwardCount = forwardCount) }
    }

    fun restoreRootSourceHistory(sentenceOffset: Int?) {
        val text = focusedCue()?.text ?: return
        if (sentenceOffset != null && sentenceOffset !in 0..text.length) return
        updateLookup { it.copy(sentenceOffset = sentenceOffset) }
    }

    fun entryForPopup(popupId: String, index: Int): LookupResult? {
        if (index < 0) return null
        val lookup = local.value.lookup
        return if (isLiveRootPopupId(popupId)) {
            lookup.results.getOrNull(index)
        } else {
            lookup.popups.firstOrNull { it.id == popupId }?.state?.results?.getOrNull(index)
        }
    }

    fun createPopup(selection: ReaderSelectionData, options: LookupPopupOptions): Pair<LookupPopupItem, Int>? =
        createLookupPopupItem(
            selection = selection,
            options = options,
            dictionaryStyles = local.value.dictionaryStyles,
            lookup = { text, maxResults, scanLength ->
                lookupRepository.lookup(text, maxResults, scanLength, options.dictionarySettings.lookupOptions())
            },
        )

    /** Opens a recursive popup for a word tapped inside the root results; returns the highlight length. */
    fun openRootPopup(selection: ReaderSelectionData, options: LookupPopupOptions): Int? {
        val (popup, highlightCount) = createPopup(selection, options) ?: run {
            setPopups(emptyList())
            return null
        }
        setPopups(listOf(popup))
        return highlightCount
    }

    fun setPopups(popups: List<LookupPopupItem>) {
        local.update { state ->
            state.copy(
                lookup = state.lookup.copy(popups = popups),
                ocrSelection = if (popups.isEmpty()) null else state.ocrSelection,
                ocrActiveMatchCount = if (popups.isEmpty()) 0 else state.ocrActiveMatchCount,
            )
        }
    }

    fun dismissRootPopup() {
        local.update { state ->
            state.copy(
                lookup = LiveLookupState(clearSelectionSignal = state.lookup.clearSelectionSignal + 1),
                ocrSelection = null,
                ocrActiveMatchCount = 0,
            )
        }
        reconcile(repository.state.value)
    }

    /** Loads the cached screenshot for an OCR capture cue so the overlay can render it. */
    fun requestOcrScreenshot(cueRef: AnkiLiveCueRef) {
        val cachedPath = local.value.ocrImagePaths[cueRef]
        if (cachedPath != null) {
            local.update { it.copy(ocrImage = LiveOcrImageState.Ready(cueRef, cachedPath)) }
            return
        }
        when (val current = local.value.ocrImage) {
            is LiveOcrImageState.Loading if current.cueRef == cueRef -> return
            is LiveOcrImageState.Ready if current.cueRef == cueRef -> return
            else -> Unit
        }
        ocrImageJob?.cancel()
        local.update { it.copy(ocrImage = LiveOcrImageState.Loading(cueRef)) }
        ocrImageJob = scope.launch {
            val next = when (val result = repository.fetchPreview(AnkiScreenshotRequest(cueRef, animated = false))) {
                is LivePreviewResult.Ready -> LiveOcrImageState.Ready(cueRef, result.path)
                is LivePreviewResult.Failed -> LiveOcrImageState.Failed(cueRef, result.message)
            }
            local.update { state ->
                val updatedPaths = if (next is LiveOcrImageState.Ready) {
                    state.ocrImagePaths + (cueRef to next.path)
                } else {
                    state.ocrImagePaths
                }
                val updatedImage = if ((state.ocrImage as? LiveOcrImageState.Loading)?.cueRef == cueRef) {
                    next
                } else {
                    state.ocrImage
                }
                state.copy(ocrImage = updatedImage, ocrImagePaths = updatedPaths)
            }
        }
    }

    /** Pre-fetches a cue screenshot for transcript thumbnails without disturbing the main overlay state. */
    fun ensureCueThumbnail(cueRef: AnkiLiveCueRef) {
        if (cueRef in local.value.ocrImagePaths) return
        if (!inFlightThumbnails.add(cueRef)) return
        scope.launch {
            try {
                val result = repository.fetchPreview(AnkiScreenshotRequest(cueRef, animated = false))
                if (result is LivePreviewResult.Ready) {
                    local.update { state ->
                        state.copy(ocrImagePaths = state.ocrImagePaths + (cueRef to result.path))
                    }
                }
            } finally {
                inFlightThumbnails.remove(cueRef)
            }
        }
    }

    /** Looks up a tapped word on an OCR screenshot block and opens a floating popup anchored to it. */
    fun lookupOcrTap(
        selection: OcrSelection,
        readerSelection: ReaderSelectionData,
        options: LookupPopupOptions,
    ) {
        val styles = local.value.dictionaryStyles.ifEmpty {
            runCatching { lookupRepository.dictionaryStyles() }.getOrDefault(emptyMap())
        }
        val created = createLookupPopupItem(
            selection = readerSelection,
            options = options,
            dictionaryStyles = styles,
            lookup = { text, maxResults, scanLength ->
                lookupRepository.lookup(text, maxResults, scanLength, options.dictionarySettings.lookupOptions())
            },
        )
        if (created == null) {
            dismissOcrPopups()
            return
        }
        val state = uiState.value
        val session = activeSession()
        val cue = focusedCue()
        val title = session?.let { it.info.title.ifBlank { state.hostName(it.hostId) } }.orEmpty()
        val ref = if (session != null && cue != null) {
            AnkiLiveCueRef(session.hostId, session.info.id, session.info.trackId, cue.id)
        } else {
            null
        }
        val screenshot = ref?.takeIf { session?.info?.has(LiveCapability.Screenshot) == true }
            ?.let { AnkiScreenshotRequest(it, animated = false) }
        val ankiContext = AnkiMiningContext(
            sentence = selection.sentence,
            sentenceOffset = selection.sentenceOffset,
            documentTitle = title.ifBlank { null },
            screenshot = screenshot,
        )
        val (popup, highlightCount) = created
        val popupWithContext = popup.copy(state = popup.state.copy(ankiContext = ankiContext))
        local.update { current ->
            current.copy(
                dictionaryStyles = styles,
                ocrSelection = selection,
                ocrActiveMatchCount = highlightCount,
                lookup = current.lookup.copy(popups = listOf(popupWithContext)),
            )
        }
    }

    fun dismissOcrPopups() {
        local.update { state ->
            state.copy(
                ocrSelection = null,
                ocrActiveMatchCount = 0,
                lookup = state.lookup.copy(popups = emptyList()),
            )
        }
        reconcile(repository.state.value)
    }

    /**
     * Mining context for the focused cue: the cue text as the sentence, the session title
     * (with the cue time for timed sessions) as `{document-title}`, and the bridge media the
     * session can produce: an animated clip or a screenshot for `{image}`, and the cue's audio
     * for `{sentence-audio}`.
     */
    fun rootMiningContext(): AnkiMiningContext? {
        val state = uiState.value
        val session = activeSession() ?: return null
        val cue = focusedCue() ?: return null
        val title = session.info.title.ifBlank { state.hostName(session.hostId) }
        val ref = AnkiLiveCueRef(session.hostId, session.info.id, session.info.trackId, cue.id)
        val timed = session.kind.isTimed && cue.isTimed
        val screenshot = when {
            timed && session.info.has(LiveCapability.Clip) -> AnkiScreenshotRequest(ref, animated = true)
            session.info.has(LiveCapability.Screenshot) -> AnkiScreenshotRequest(ref, animated = false)
            else -> null
        }
        return AnkiMiningContext(
            sentence = cue.text,
            sentenceOffset = local.value.lookup.sentenceOffset,
            documentTitle = (if (timed) liveTimestampedTitle(title, cue.startMs ?: 0) else title).ifBlank { null },
            screenshot = screenshot,
            sentenceAudio = ref.takeIf { timed && session.info.has(LiveCapability.Audio) },
        )
    }

    /** Fetches a preview of the cue's picture for the mining sheet. */
    fun requestPreview(request: AnkiScreenshotRequest) {
        previewJob?.cancel()
        local.update { it.copy(preview = LivePreviewState.Loading) }
        previewJob = scope.launch {
            val next = when (val result = repository.fetchPreview(request)) {
                is LivePreviewResult.Ready -> LivePreviewState.Ready(result.path)
                is LivePreviewResult.Failed -> {
                    showMessage(result.message)
                    LivePreviewState.Failed
                }
            }
            local.update { it.copy(preview = next) }
        }
    }

    fun clearPreview() {
        previewJob?.cancel()
        local.update { it.copy(preview = LivePreviewState.Idle) }
    }

    /** Reports a mine outcome; successes are celebrated app-wide, failures get a snackbar. */
    fun onCardMined(mined: Boolean) {
        if (!mined) showMessage(UiText.Resource(R.string.live_card_failed))
    }

    fun showMessage(message: UiText) {
        local.update { if (it.messages.lastOrNull() == message) it else it.copy(messages = it.messages + message) }
    }

    fun consumeMessage(message: UiText) {
        local.update { if (it.messages.firstOrNull() == message) it.copy(messages = it.messages.drop(1)) else it }
    }

    private fun updateLookup(transform: (LiveLookupState) -> LiveLookupState) {
        local.update { it.copy(lookup = transform(it.lookup)) }
    }

    internal companion object {
        const val TickMillis = 250L
    }
}
