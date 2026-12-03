package moe.antimony.hoshi.features.ocr

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.view.MotionEvent
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiUiDependencies
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.anki.AnkiMiningPayload
import moe.antimony.hoshi.features.anki.AnkiOperationErrorDialog
import moe.antimony.hoshi.features.anki.AnkiViewModel
import moe.antimony.hoshi.features.audio.WordAudioPlayer
import moe.antimony.hoshi.features.audio.withLocalizedSourceNames
import moe.antimony.hoshi.features.dictionary.DictionaryImageRequestHandler
import moe.antimony.hoshi.features.dictionary.LookupPopupAssets
import moe.antimony.hoshi.features.dictionary.LookupPopupHtml
import moe.antimony.hoshi.features.dictionary.LookupPopupIframeWebViewClient
import moe.antimony.hoshi.features.dictionary.LookupPopupItem
import moe.antimony.hoshi.features.dictionary.closeChildPopups
import moe.antimony.hoshi.features.dictionary.closeChildPopupsAndClearSelection
import moe.antimony.hoshi.features.dictionary.closeChildPopupsForScrolledParent
import moe.antimony.hoshi.features.dictionary.dictionarySearchIframePopupsAfterSwipeDismiss
import moe.antimony.hoshi.features.dictionary.dictionarySearchPopupOptions
import moe.antimony.hoshi.features.dictionary.lookupPopupIframeHostHtml
import moe.antimony.hoshi.features.dictionary.openPopupExternalLink
import moe.antimony.hoshi.features.dictionary.withLookupPopupVisualOptions
import moe.antimony.hoshi.features.reader.MineScreenshotPreview
import moe.antimony.hoshi.features.reader.MineSentenceMode
import moe.antimony.hoshi.features.reader.MineWithOptionsRequest
import moe.antimony.hoshi.features.reader.MineWithOptionsSheetHost
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeCallbackHolder
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeCallbacks
import moe.antimony.hoshi.features.reader.ReaderLookupPopupBridgeMessage
import moe.antimony.hoshi.features.reader.ReaderLookupPopupFramePayload
import moe.antimony.hoshi.features.reader.ReaderLookupPopupFrameRect
import moe.antimony.hoshi.features.reader.ReaderLookupPopupIframeSync
import moe.antimony.hoshi.features.reader.ReaderLookupPopupResourceHandler
import moe.antimony.hoshi.features.reader.ReaderLookupPopupViewport
import moe.antimony.hoshi.features.reader.ReaderLookupPopupWebBridge
import moe.antimony.hoshi.features.reader.ReaderPopupHistoryCounts
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.features.reader.ReaderSettings
import moe.antimony.hoshi.features.reader.readerLookupPopupIframeUrl
import moe.antimony.hoshi.features.reader.readerPopupBooleanMapJson
import moe.antimony.hoshi.features.reader.readerPopupMineReplyJson
import moe.antimony.hoshi.ui.asString
import moe.antimony.hoshi.ui.resolve
import moe.antimony.hoshi.ui.theme.HoshiWebView
import moe.antimony.hoshi.ui.theme.LocalHoshiDarkTheme
import moe.antimony.hoshi.ui.theme.hoshiContainerBorder
import moe.antimony.hoshi.ui.theme.hoshiSurfaces
import moe.antimony.hoshi.webview.applyHoshiWebViewSecurityDefaults
import org.json.JSONObject.quote

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhotoOcrView(
    readerSettings: ReaderSettings,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val coroutineScope = rememberCoroutineScope()
    val appContainer = LocalHoshiUiDependencies.current
    val viewModel: PhotoOcrViewModel = hiltViewModel()
    val ankiViewModel: AnkiViewModel = hiltViewModel()

    val engineMode by viewModel.engineMode.collectAsStateWithLifecycle()
    val modelState by viewModel.modelState.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val ankiUiState by ankiViewModel.uiState.collectAsStateWithLifecycle()
    val profileState by appContainer.profileRepository.state.collectAsStateWithLifecycle()
    val contentLanguageProfile = profileState.effectiveContentLanguageProfile

    val assets = remember(context) { LookupPopupAssets.load(context) }
    val dictionaryRepository = appContainer.dictionaryRepository
    val fontManager = appContainer.readerFontManager
    val fontLibraryState by fontManager.libraryState.collectAsStateWithLifecycle()
    val fontFaceCss = remember(fontManager, fontLibraryState.revision) { fontManager.popupFontFaceCss() }
    val popupDarkMode = LocalHoshiDarkTheme.current

    var capturePath by rememberSaveable { mutableStateOf<String?>(null) }
    var pickedUriString by rememberSaveable { mutableStateOf<String?>(null) }
    var photoLoadNonce by rememberSaveable { mutableIntStateOf(0) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var launchError by remember { mutableStateOf<String?>(null) }
    var showBoxes by rememberSaveable { mutableStateOf(true) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var popupWebView by remember { mutableStateOf<WebView?>(null) }
    var childHistories by remember { mutableStateOf<Map<String, ReaderPopupHistoryCounts>>(emptyMap()) }
    var mineWithOptionsRequest by remember { mutableStateOf<MineWithOptionsRequest?>(null) }
    var ankiOperationError by remember { mutableStateOf<Throwable?>(null) }
    var ankiSyncWarning by remember { mutableStateOf<Throwable?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    val captureFile = remember(context) { createOcrCaptureFile(context) }
    val bridgeCallbackHolder = remember { ReaderLookupPopupBridgeCallbackHolder() }

    val unavailableText = stringResource(R.string.photo_ocr_camera_unavailable)
    val permissionDeniedText = stringResource(R.string.photo_ocr_camera_permission_denied)
    val decodeFailedText = stringResource(R.string.photo_ocr_image_failed)
    val noTextFoundText = stringResource(R.string.photo_ocr_no_text)
    val findingText = stringResource(R.string.photo_ocr_finding_text)
    val noAudioFoundText = stringResource(R.string.audio_no_audio_found)
    val audioLoadingText = stringResource(R.string.loading)

    AnkiOperationErrorDialog(ankiOperationError) { ankiOperationError = null }
    AnkiOperationErrorDialog(ankiSyncWarning, R.string.anki_sync_failed) { ankiSyncWarning = null }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        launchError = null
        if (saved) {
            pickedUriString = null
            capturePath = captureFile.absolutePath
            photoLoadNonce += 1
        }
    }

    val galleryFallbackLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        launchError = null
        if (uri != null) {
            capturePath = null
            pickedUriString = uri.toString()
            photoLoadNonce += 1
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        launchError = null
        if (uri != null) {
            capturePath = null
            pickedUriString = uri.toString()
            photoLoadNonce += 1
        }
    }

    fun startCameraCapture() {
        captureFile.delete()
        val uri = runCatching { ocrCaptureUri(context, captureFile) }.getOrNull()
        if (uri == null) {
            launchError = decodeFailedText
            return
        }
        try {
            cameraLauncher.launch(uri)
        } catch (_: ActivityNotFoundException) {
            launchError = unavailableText
        } catch (_: SecurityException) {
            launchError = permissionDeniedText
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCameraCapture()
        } else {
            launchError = permissionDeniedText
        }
    }

    fun launchCamera() {
        launchError = null
        viewModel.dismissPopups()
        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCameraCapture()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    fun launchGallery() {
        launchError = null
        viewModel.dismissPopups()
        try {
            galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: ActivityNotFoundException) {
            try {
                galleryFallbackLauncher.launch("image/*")
            } catch (_: ActivityNotFoundException) {
                launchError = decodeFailedText
            }
        }
    }

    fun closeScreen() {
        viewModel.clearPhotoState()
        captureFile.delete()
        onClose()
    }

    BackHandler(enabled = uiState.popups.isNotEmpty()) {
        childHistories = emptyMap()
        viewModel.dismissPopups()
    }
    BackHandler(enabled = uiState.popups.isEmpty()) {
        closeScreen()
    }

    DisposableEffect(Unit) {
        onDispose {
            bitmap?.takeUnless { it.isRecycled }?.recycle()
            captureFile.delete()
        }
    }

    LaunchedEffect(capturePath, pickedUriString, photoLoadNonce, contentLanguageProfile.composeLocaleTag, engineMode) {
        val decoded = when {
            capturePath != null -> withContext(Dispatchers.IO) { decodeCapture(File(capturePath!!)) }
            pickedUriString != null -> withContext(Dispatchers.IO) {
                decodePhotoUri(context, Uri.parse(pickedUriString!!))
            }
            else -> {
                bitmap?.takeUnless { it.isRecycled }?.recycle()
                bitmap = null
                viewModel.clearPhotoState()
                return@LaunchedEffect
            }
        }
        if (decoded == null) {
            bitmap?.takeUnless { it.isRecycled }?.recycle()
            bitmap = null
            viewModel.clearPhotoState()
            launchError = decodeFailedText
            return@LaunchedEffect
        }
        val previous = bitmap
        bitmap = decoded
        if (previous != null && previous !== decoded && !previous.isRecycled) {
            previous.recycle()
        }
        if (engineMode == OcrEngineMode.OFFLINE_LOCAL && modelState !is OcrModelState.Ready) {
            return@LaunchedEffect
        }
        viewModel.recognizePhoto(
            bitmap = decoded,
            languageCode = contentLanguageProfile.composeLocaleTag,
            noTextMessage = noTextFoundText,
            failedMessage = decodeFailedText,
        )
    }

    val popupOptions = dictionarySearchPopupOptions(
        readerSettings = readerSettings,
        dictionarySettings = uiState.dictionarySettings,
        darkMode = popupDarkMode,
        audioSettings = uiState.audioSettings,
        contentLanguageProfile = contentLanguageProfile,
        topInset = 0.0,
    )
    val viewport = remember(viewportSize, density) {
        ReaderLookupPopupViewport(
            width = with(density) { viewportSize.width.toDp().value.toDouble() },
            height = with(density) { viewportSize.height.toDp().value.toDouble() },
        )
    }
    val themedPopups = remember(
        uiState.popups,
        popupDarkMode,
        readerSettings.eInkMode,
        uiState.audioSettings,
        readerSettings.popupScale,
    ) {
        uiState.popups.withLookupPopupVisualOptions(
            darkMode = popupDarkMode,
            eInkMode = readerSettings.eInkMode,
            audioSettings = uiState.audioSettings,
            popupScale = readerSettings.popupScale,
        )
    }
    val popupAudioSettings = uiState.audioSettings.withLocalizedSourceNames()
    val iframeDocument = remember(
        uiState.dictionaryStyles,
        uiState.dictionarySettings,
        readerSettings.popupSwipeToDismiss,
        readerSettings.popupSwipeThreshold,
        readerSettings.popupReducedMotionScrolling,
        readerSettings.popupReducedMotionScrollPercent,
        readerSettings.popupReducedMotionSwipeThreshold,
        popupAudioSettings,
        ankiUiState.popupSettings,
        fontFaceCss,
        readerSettings.popupScale,
        contentLanguageProfile,
        noAudioFoundText,
        audioLoadingText,
    ) {
        LookupPopupHtml.renderIframeDocument(
            assets = null,
            assetVersion = assets.hashCode(),
            dictionaryStyles = uiState.dictionaryStyles,
            settings = uiState.dictionarySettings,
            swipeToDismiss = readerSettings.popupSwipeToDismiss,
            swipeThreshold = readerSettings.popupSwipeThreshold,
            reducedMotionScrolling = readerSettings.popupReducedMotionScrolling,
            reducedMotionScrollPercent = readerSettings.popupReducedMotionScrollPercent,
            reducedMotionSwipeThreshold = readerSettings.popupReducedMotionSwipeThreshold,
            audioSettings = popupAudioSettings,
            noAudioFoundText = noAudioFoundText,
            audioLoadingText = audioLoadingText,
            ankiSettings = ankiUiState.popupSettings,
            fontFaceCss = fontFaceCss,
            popupScale = readerSettings.popupScale,
            contentLanguageProfile = contentLanguageProfile,
        )
    }
    val currentIframeDocument = rememberUpdatedState(iframeDocument)
    val iframeUrl = remember(iframeDocument) { readerLookupPopupIframeUrl(iframeDocument.hashCode()) }
    val resourceHandler = remember(context, assets, fontManager, appContainer.audioRequestHandler, dictionaryRepository) {
        ReaderLookupPopupResourceHandler(
            context = context.applicationContext,
            assets = assets,
            fontManager = fontManager,
            audioRequestHandler = appContainer.audioRequestHandler,
            imageRequestHandler = DictionaryImageRequestHandler(dictionaryRepository::dictionaryMedia),
            iframeDocument = { currentIframeDocument.value },
        )
    }
    val iframePayloads = remember(themedPopups, childHistories, viewport, iframeUrl) {
        themedPopups.mapIndexed { index, popup ->
            val history = childHistories[popup.id] ?: ReaderPopupHistoryCounts()
            ReaderLookupPopupFramePayload.fromPopup(
                popup = popup,
                popupIndex = index,
                viewport = viewport,
                backCount = history.backCount,
                forwardCount = history.forwardCount,
                iframeUrl = iframeUrl,
            )
        }
    }

    fun replyIframeMessage(popupId: String, messageId: String, bodyJson: String) {
        popupWebView?.evaluateJavascript(
            """
                window.hoshiReaderPopupHost &&
                window.hoshiReaderPopupHost.resolveMessage(${quote(popupId)}, ${quote(messageId)}, $bodyJson)
            """.trimIndent(),
            null,
        )
    }

    fun highlightIframeSelection(popupId: String, highlightCount: Int) {
        popupWebView?.evaluateJavascript(
            """
                window.hoshiReaderPopupHost &&
                window.hoshiReaderPopupHost.highlightSelection(${quote(popupId)}, $highlightCount)
            """.trimIndent(),
            null,
        )
    }

    fun setPopups(next: List<LookupPopupItem>) {
        val activeIds = next.mapTo(mutableSetOf()) { it.id }
        childHistories = childHistories.filterKeys(activeIds::contains)
        viewModel.setPopups(next)
    }

    fun bumpHistory(popupId: String, transform: (ReaderPopupHistoryCounts) -> ReaderPopupHistoryCounts?) {
        val current = childHistories[popupId] ?: ReaderPopupHistoryCounts()
        val updated = transform(current) ?: return
        childHistories = childHistories + (popupId to updated)
    }

    fun handleBridgeMessage(message: ReaderLookupPopupBridgeMessage) {
        when (message) {
            is ReaderLookupPopupBridgeMessage.OpenLink -> context.openPopupExternalLink(message.url)
            is ReaderLookupPopupBridgeMessage.TapOutside -> {
                val index = uiState.popups.indexOfFirst { it.id == message.popupId }
                if (index < 0 || index == 0) {
                    setPopups(emptyList())
                } else {
                    setPopups(closeChildPopupsAndClearSelection(uiState.popups, index - 1))
                }
            }
            is ReaderLookupPopupBridgeMessage.SwipeDismiss -> {
                val dismissal = dictionarySearchIframePopupsAfterSwipeDismiss(
                    popups = uiState.popups,
                    popupId = message.popupId,
                )
                setPopups(dismissal.popups)
            }
            is ReaderLookupPopupBridgeMessage.PopupScrolled -> {
                val index = uiState.popups.indexOfFirst { it.id == message.popupId }
                if (index >= 0) {
                    setPopups(closeChildPopupsForScrolledParent(uiState.popups, index))
                }
            }
            is ReaderLookupPopupBridgeMessage.TextSelected -> {
                val parentIndex = uiState.popups.indexOfFirst { it.id == message.popupId }.takeIf { it >= 0 } ?: return
                val parentPopup = uiState.popups[parentIndex]
                val created = viewModel.createChildPopup(
                    selection = message.selection,
                    options = popupOptions.copy(
                        isVertical = parentPopup.state.isVertical,
                    ),
                )
                if (created == null) {
                    highlightIframeSelection(message.popupId, 0)
                } else {
                    val (childPopup, highlightCount) = created
                    setPopups(closeChildPopups(uiState.popups, parentIndex) + childPopup)
                    highlightIframeSelection(message.popupId, highlightCount)
                }
            }
            is ReaderLookupPopupBridgeMessage.LookupRedirect -> {
                val messageId = message.messageId ?: return
                val popup = uiState.popups.firstOrNull { it.id == message.popupId } ?: return
                val results = viewModel.lookupRedirect(message.query)
                if (results.isNotEmpty()) {
                    setPopups(
                        uiState.popups.map { existing ->
                            if (existing.id == popup.id) {
                                existing.copy(state = existing.state.copy(results = results))
                            } else {
                                existing
                            }
                        },
                    )
                    bumpHistory(message.popupId) { it.copy(backCount = it.backCount + 1, forwardCount = 0) }
                }
                replyIframeMessage(message.popupId, messageId, results.size.toString())
            }
            is ReaderLookupPopupBridgeMessage.KanjiRedirect -> {
                val messageId = message.messageId ?: return
                val result = viewModel.lookupKanji(message.kanji)
                replyIframeMessage(
                    message.popupId,
                    messageId,
                    if (result.entries.isEmpty()) "null" else LookupPopupHtml.kanjiJsonString(result),
                )
            }
            is ReaderLookupPopupBridgeMessage.KanjiRedirectCommitted -> {
                bumpHistory(message.popupId) { it.copy(backCount = it.backCount + 1, forwardCount = 0) }
            }
            is ReaderLookupPopupBridgeMessage.GetEntry -> {
                val messageId = message.messageId ?: return
                replyIframeMessage(
                    popupId = message.popupId,
                    messageId = messageId,
                    bodyJson = viewModel.entryForPopup(message.popupId, message.index)
                        ?.let(LookupPopupHtml::entryJsonString) ?: "null",
                )
            }
            is ReaderLookupPopupBridgeMessage.PlayWordAudio -> {
                WordAudioPlayer.get(context).play(message.url, message.mode)
            }
            is ReaderLookupPopupBridgeMessage.DuplicateCheck -> {
                val messageId = message.messageId ?: return
                ankiViewModel.duplicateStatesAsync(message.valuesByHandlebar) { states ->
                    replyIframeMessage(message.popupId, messageId, readerPopupBooleanMapJson(states))
                }
            }
            is ReaderLookupPopupBridgeMessage.MineEntry -> {
                val messageId = message.messageId ?: return
                val popup = uiState.popups.firstOrNull { it.id == message.popupId } ?: return
                ankiViewModel.mineEntryWithResultAsync(
                    formatId = message.formatId,
                    rawPayload = message.payloadJson,
                    context = popup.state.ankiContext,
                    onWarning = { warning ->
                        coroutineScope.launch { snackbarHostState.showSnackbar(warning.resolve(context)) }
                    },
                    onError = { ankiOperationError = it },
                    onSynchronizationFailure = { ankiSyncWarning = it },
                ) { result ->
                    replyIframeMessage(message.popupId, messageId, readerPopupMineReplyJson(result))
                }
            }
            is ReaderLookupPopupBridgeMessage.MineWithOptions -> {
                val messageId = message.messageId ?: return
                val popup = uiState.popups.firstOrNull { it.id == message.popupId } ?: return
                val term = runCatching { AnkiMiningPayload.fromJson(message.payloadJson).expression }
                    .getOrNull().orEmpty()
                if (term.isBlank()) {
                    replyIframeMessage(message.popupId, messageId, false.toString())
                    return
                }
                mineWithOptionsRequest = MineWithOptionsRequest(
                    popupId = message.popupId,
                    messageId = messageId,
                    payloadJson = message.payloadJson,
                    baseContext = popup.state.ankiContext,
                    term = term,
                    formatId = message.formatId,
                )
            }
            is ReaderLookupPopupBridgeMessage.ShowNotes -> {
                val messageId = message.messageId ?: return
                ankiViewModel.showNotesAsync(message.formatId, message.valuesByHandlebar, message.noteId) { shown ->
                    replyIframeMessage(message.popupId, messageId, shown.toString())
                }
            }
            is ReaderLookupPopupBridgeMessage.NavigateBack -> {
                bumpHistory(message.popupId) {
                    if (it.backCount > 0) it.copy(backCount = it.backCount - 1, forwardCount = it.forwardCount + 1) else null
                }
            }
            is ReaderLookupPopupBridgeMessage.NavigateForward -> {
                bumpHistory(message.popupId) {
                    if (it.forwardCount > 0) it.copy(backCount = it.backCount + 1, forwardCount = it.forwardCount - 1) else null
                }
            }
            is ReaderLookupPopupBridgeMessage.ContentReady,
            is ReaderLookupPopupBridgeMessage.ScrollState,
            is ReaderLookupPopupBridgeMessage.SourceHistoryRestored,
            is ReaderLookupPopupBridgeMessage.SasayakiReplayCue,
            is ReaderLookupPopupBridgeMessage.SasayakiTogglePlayback,
            is ReaderLookupPopupBridgeMessage.SasayakiPlayForward,
            is ReaderLookupPopupBridgeMessage.TtsReplaySentence,
            is ReaderLookupPopupBridgeMessage.TtsTogglePlayback,
            is ReaderLookupPopupBridgeMessage.TtsPlayForward,
            -> Unit
        }
    }
    bridgeCallbackHolder.callbacks = ReaderLookupPopupBridgeCallbacks(::handleBridgeMessage)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = hoshiSurfaces.page,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.photo_ocr_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = ::closeScreen,
                        modifier = Modifier.testTag("photo_ocr_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            val next = if (engineMode == OcrEngineMode.GOOGLE_LENS) {
                                OcrEngineMode.OFFLINE_LOCAL
                            } else {
                                OcrEngineMode.GOOGLE_LENS
                            }
                            viewModel.setEngineMode(next)
                        },
                        modifier = Modifier.testTag("photo_ocr_engine_toggle_button"),
                    ) {
                        Icon(
                            imageVector = if (engineMode == OcrEngineMode.GOOGLE_LENS) {
                                Icons.Rounded.Cloud
                            } else {
                                Icons.Rounded.CloudOff
                            },
                            contentDescription = stringResource(
                                if (engineMode == OcrEngineMode.GOOGLE_LENS) {
                                    R.string.photo_ocr_engine_cloud
                                } else {
                                    R.string.photo_ocr_engine_offline
                                },
                            ),
                        )
                    }
                    if (bitmap != null) {
                        IconButton(
                            onClick = { showBoxes = !showBoxes },
                            modifier = Modifier.testTag("photo_ocr_toggle_boxes_button"),
                        ) {
                            Icon(
                                imageVector = if (showBoxes) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                contentDescription = stringResource(R.string.photo_ocr_toggle_boxes),
                            )
                        }
                        IconButton(
                            onClick = ::launchCamera,
                            modifier = Modifier.testTag("photo_ocr_retake_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PhotoCamera,
                                contentDescription = stringResource(R.string.photo_ocr_take_photo),
                            )
                        }
                        IconButton(
                            onClick = ::launchGallery,
                            modifier = Modifier.testTag("photo_ocr_gallery_action_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PhotoLibrary,
                                contentDescription = stringResource(R.string.photo_ocr_pick_photo),
                            )
                        }
                    }
                },
            )
        },
    ) { paddingValues ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .onSizeChanged { viewportSize = it },
        ) {
            val canvasWidth = with(density) { maxWidth.toPx() }
            val canvasHeight = with(density) { maxHeight.toPx() }
            val currentBitmap = bitmap

            if (engineMode == OcrEngineMode.OFFLINE_LOCAL && modelState !is OcrModelState.Ready) {
                PhotoOcrModelSetupCard(
                    state = modelState,
                    onDownload = viewModel::downloadModels,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else if (currentBitmap == null) {
                PhotoOcrPickerLanding(
                    errorMessage = launchError ?: uiState.errorMessage,
                    onTakePhoto = ::launchCamera,
                    onPickGallery = ::launchGallery,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                val fittedRect = fitImageRect(
                    imgWidth = currentBitmap.width,
                    imgHeight = currentBitmap.height,
                    canvasWidth = canvasWidth,
                    canvasHeight = canvasHeight,
                )
                val canvasBlocks = remember(uiState.imageBlocks, fittedRect, canvasWidth, canvasHeight) {
                    remapBlocksToCanvas(uiState.imageBlocks, fittedRect, canvasWidth, canvasHeight)
                }

                Image(
                    bitmap = currentBitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )

                OcrBlockCanvas(
                    blocks = canvasBlocks,
                    activeBlockIndex = uiState.selection?.blockIndex,
                    activeMatchCount = uiState.activeMatchCount,
                    activeMatchOffset = uiState.activeMatchOffset,
                    selection = uiState.selection,
                    showBoxes = showBoxes,
                    onBlockTapped = { blockIndex, tapped, tapX, tapY ->
                        val charOffset = tapped.charOffsetAt(tapX, tapY, canvasWidth, canvasHeight)
                        val orderedOffset = tapped.toOrderedOffset(charOffset)
                        val text = tapped.orderedFullText
                        val existing = uiState.selection
                        if (existing?.blockIndex == blockIndex && existing.sentenceOffset == orderedOffset) {
                            setPopups(emptyList())
                        } else if (orderedOffset in text.indices && isLookupStartChar(text[orderedOffset])) {
                            val lookupString = extractOcrLookupString(text, orderedOffset)
                            if (lookupString.isNotBlank()) {
                                val anchorX = tapped.xmin * canvasWidth
                                val anchorY = tapped.ymin * canvasHeight
                                val anchorW = (tapped.xmax - tapped.xmin) * canvasWidth
                                val anchorH = (tapped.ymax - tapped.ymin) * canvasHeight
                                val ocrSelection = OcrSelection(
                                    blockIndex = blockIndex,
                                    canvasBlock = tapped,
                                    lookupString = lookupString,
                                    sentence = text,
                                    sentenceOffset = orderedOffset,
                                    anchorX = anchorX,
                                    anchorY = anchorY,
                                    anchorWidth = anchorW,
                                    anchorHeight = anchorH,
                                )
                                val readerSelection = ReaderSelectionData(
                                    text = lookupString,
                                    sentence = text,
                                    rect = ReaderSelectionRect(
                                        x = with(density) { anchorX.toDp().value.toDouble() },
                                        y = with(density) { anchorY.toDp().value.toDouble() },
                                        width = with(density) { anchorW.toDp().value.toDouble() },
                                        height = with(density) { anchorH.toDp().value.toDouble() },
                                    ),
                                    normalizedOffset = orderedOffset,
                                    sentenceOffset = orderedOffset,
                                )
                                viewModel.lookupTappedSelection(
                                    bitmap = currentBitmap,
                                    selection = ocrSelection,
                                    readerSelection = readerSelection,
                                    options = popupOptions.copy(isVertical = tapped.vertical),
                                )
                            } else {
                                setPopups(emptyList())
                            }
                        } else {
                            setPopups(emptyList())
                        }
                    },
                    onEmptyTap = { setPopups(emptyList()) },
                )

                OcrStatusOverlay(
                    isLoading = uiState.isRecognizing,
                    error = uiState.errorMessage.takeIf { !uiState.isRecognizing },
                    loadingText = findingText,
                    modifier = Modifier.align(Alignment.Center),
                )

                if (uiState.popups.isNotEmpty()) {
                    PhotoOcrPopupHost(
                        callbackHolder = bridgeCallbackHolder,
                        resourceHandler = resourceHandler,
                        popupFrames = iframePayloads.map { it.frame },
                        onWebViewChanged = { popupWebView = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (viewport.width > 0 && viewport.height > 0) {
                        ReaderLookupPopupIframeSync(
                            webView = popupWebView,
                            payloads = iframePayloads,
                            rootHighlight = null,
                        )
                    }
                }
            }

            MineWithOptionsSheetHost(
                request = mineWithOptionsRequest,
                mine = { formatId, payloadJson, miningContext, onResult ->
                    ankiViewModel.mineEntryWithResultAsync(
                        formatId = formatId,
                        rawPayload = payloadJson,
                        context = miningContext,
                        onWarning = { warning ->
                            coroutineScope.launch { snackbarHostState.showSnackbar(warning.resolve(context)) }
                        },
                        onError = { ankiOperationError = it },
                        onSynchronizationFailure = { ankiSyncWarning = it },
                    ) { result ->
                        onResult(result)
                    }
                },
                reply = ::replyIframeMessage,
                onClose = { mineWithOptionsRequest = null },
                sentenceMode = MineSentenceMode.InBookSentence,
                screenshotPreview = uiState.croppedImagePath?.let { path ->
                    MineScreenshotPreview(path = path, loading = false)
                },
            )
        }
    }
}

@Composable
private fun PhotoOcrModelSetupCard(
    state: OcrModelState,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(24.dp),
        shape = MaterialTheme.shapes.large,
        color = hoshiSurfaces.group,
        border = hoshiContainerBorder(),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.photo_ocr_models_title),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Text(
                text = when (state) {
                    OcrModelState.UnsupportedAbi -> stringResource(R.string.photo_ocr_unsupported_device)
                    is OcrModelState.Downloading -> stringResource(R.string.photo_ocr_downloading_models)
                    is OcrModelState.Error -> state.message
                    OcrModelState.NotDownloaded,
                    OcrModelState.Ready,
                    -> stringResource(R.string.photo_ocr_models_description)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (state is OcrModelState.Error) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                textAlign = TextAlign.Center,
            )
            when (state) {
                is OcrModelState.Downloading -> {
                    if (state.progress != null) {
                        LinearProgressIndicator(
                            progress = { state.progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                OcrModelState.NotDownloaded,
                is OcrModelState.Error,
                -> {
                    Button(
                        onClick = onDownload,
                        modifier = Modifier.testTag("photo_ocr_download_models_button"),
                    ) {
                        Icon(imageVector = Icons.Rounded.Download, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(text = stringResource(R.string.photo_ocr_download_models))
                    }
                }
                OcrModelState.UnsupportedAbi,
                OcrModelState.Ready,
                -> Unit
            }
        }
    }
}

@Composable
private fun PhotoOcrPickerLanding(
    errorMessage: String?,
    onTakePhoto: () -> Unit,
    onPickGallery: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.photo_ocr_picker_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onTakePhoto,
                modifier = Modifier.testTag("photo_ocr_take_photo_button"),
            ) {
                Icon(imageVector = Icons.Rounded.PhotoCamera, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(text = stringResource(R.string.photo_ocr_take_photo))
            }
            FilledTonalButton(
                onClick = onPickGallery,
                modifier = Modifier.testTag("photo_ocr_pick_photo_button"),
            ) {
                Icon(imageVector = Icons.Rounded.PhotoLibrary, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(text = stringResource(R.string.photo_ocr_pick_photo))
            }
        }
        if (!errorMessage.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private class PassThroughPopupWebView(context: Context) : HoshiWebView(context) {
    var popupFramesDp: List<ReaderLookupPopupFrameRect> = emptyList()

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            val xDp = ev.x / density
            val yDp = ev.y / density
            val insidePopup = popupFramesDp.any { frame ->
                xDp >= frame.left &&
                    xDp <= frame.left + frame.width &&
                    yDp >= frame.top &&
                    yDp <= frame.top + frame.height
            }
            if (!insidePopup) {
                return false
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PhotoOcrPopupHost(
    callbackHolder: ReaderLookupPopupBridgeCallbackHolder,
    resourceHandler: ReaderLookupPopupResourceHandler,
    popupFrames: List<ReaderLookupPopupFrameRect>,
    onWebViewChanged: (WebView) -> Unit,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            PassThroughPopupWebView(viewContext).apply {
                applyHoshiWebViewSecurityDefaults()
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                popupFramesDp = popupFrames
                ReaderLookupPopupWebBridge.install(this, callbackHolder)
                webViewClient = LookupPopupIframeWebViewClient(resourceHandler)
                loadDataWithBaseURL(
                    "https://appassets.androidplatform.net/dictionary/iframe-host.html",
                    lookupPopupIframeHostHtml(),
                    "text/html",
                    "UTF-8",
                    null,
                )
                onWebViewChanged(this)
            }
        },
        update = { webView ->
            webView.popupFramesDp = popupFrames
            webView.webViewClient = LookupPopupIframeWebViewClient(resourceHandler)
            onWebViewChanged(webView)
        },
    )
}
