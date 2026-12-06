package moe.antimony.hoshi.features.reader

import androidx.compose.runtime.Composable
import moe.antimony.hoshi.features.anki.AnkiMineResult
import moe.antimony.hoshi.features.anki.AnkiMiningContext
import moe.antimony.hoshi.features.anki.AnkiMiningPayload
import moe.antimony.hoshi.features.anki.ExampleSentence

internal data class MineWithOptionsRequest(
    val popupId: String,
    val messageId: String,
    val payloadJson: String,
    val baseContext: AnkiMiningContext,
    val term: String,
    val formatId: String? = null,
)

/** Which leading options the sheet shows (the term is always present). */
internal enum class MineSentenceMode {
    /** Reader / process-text: the term plus the in-book sentence (selected by default). */
    InBookSentence,

    /** Dictionary: just the term (no in-book sentence). */
    Term,
}

/** The Picture picked in the options sheet, resolved by the {image} marker. */
internal sealed interface MineImageChoice {
    /** No picture. */
    data object None : MineImageChoice

    /** The book cover — only offered when the surface carries one (the reader). */
    data object Cover : MineImageChoice

    /** A Bing image at [url] (with CDN [fallbackUrl] if the origin host blocks hotlinking). */
    data class Web(val url: String, val fallbackUrl: String? = null) : MineImageChoice

    /**
     * The game screenshot — only offered when the context carries a screenshot request (the VN
     * tab). [localPath] is the fetched preview when available; otherwise it is fetched on mine.
     */
    data class Screenshot(val localPath: String?) : MineImageChoice
}

/** The game screenshot preview shown in the options sheet ([path] null while loading or failed). */
internal data class MineScreenshotPreview(
    val path: String?,
    val loading: Boolean,
)

/**
 * The context committed by the options flow. A picked sentence replaces the
 * sentence (clearing the stale in-book offset); a null pick keeps the base context
 * unchanged, so "mine with options" with the in-book sentence equals instant mine.
 * [image] sets exactly one of cover/web/screenshot on the context (or none), which the
 * single {image} marker then resolves: web first, else screenshot, else cover.
 */
internal fun augmentedMiningContext(
    base: AnkiMiningContext,
    picked: String?,
    image: MineImageChoice,
): AnkiMiningContext {
    val withSentence = if (picked != null) base.copy(sentence = picked, sentenceOffset = null) else base
    return when (image) {
        MineImageChoice.None -> withSentence.copy(coverPath = null, webImageUrl = null, webImageFallbackUrl = null, screenshot = null)
        MineImageChoice.Cover -> withSentence.copy(webImageUrl = null, webImageFallbackUrl = null, screenshot = null)
        is MineImageChoice.Web -> withSentence.copy(
            coverPath = null,
            webImageUrl = image.url,
            webImageFallbackUrl = image.fallbackUrl,
            screenshot = null,
        )
        is MineImageChoice.Screenshot -> withSentence.copy(
            coverPath = null,
            webImageUrl = null,
            webImageFallbackUrl = null,
            screenshot = withSentence.screenshot?.copy(localPath = image.localPath),
        )
    }
}

/**
 * Mounts [MineWithOptionsSheet] for [request] and routes its result. Reused by the
 * reader, dictionary tab, and process-text surfaces — each supplies how to mine
 * ([mine]) and how to reply to the popup bridge ([reply]); [onClose] clears the
 * request state. The iframe promise is always answered (mine result on Add,
 * false on Cancel).
 */
@Composable
internal fun MineWithOptionsSheetHost(
    request: MineWithOptionsRequest?,
    mine: (
        formatId: String?,
        payloadJson: String,
        context: AnkiMiningContext,
        onResult: (AnkiMineResult) -> Unit,
    ) -> Unit,
    reply: (popupId: String, messageId: String, body: String) -> Unit,
    onClose: () -> Unit,
    sentenceMode: MineSentenceMode,
    screenshotPreview: MineScreenshotPreview? = null,
) {
    val req = request ?: return
    // Reader / process-text carry a real surrounding sentence; the dictionary does not.
    val inBookSentence = req.baseContext.sentence
        .takeIf { sentenceMode == MineSentenceMode.InBookSentence && it.isNotBlank() }
        ?.let { sentence -> ExampleSentence(sentence, inBookHighlights(req, sentence)) }

    MineWithOptionsSheet(
        term = req.term,
        currentSentence = inBookSentence,
        bookCoverPath = req.baseContext.coverPath,
        screenshot = screenshotPreview?.takeIf { req.baseContext.screenshot != null },
        onConfirm = { picked, image ->
            mine(req.formatId, req.payloadJson, augmentedMiningContext(req.baseContext, picked, image)) { result ->
                reply(req.popupId, req.messageId, readerPopupMineReplyJson(result))
            }
            onClose()
        },
        onDismiss = {
            reply(req.popupId, req.messageId, false.toString())
            onClose()
        },
    )
}

/**
 * Bold range for the looked-up word in the in-book sentence. Mirrors
 * `AnkiHandlebarRenderer.sentenceValue` (offset + matched surface form, with an
 * indexOf fallback) so the highlight matches the word bolded on the mined card.
 */
private fun inBookHighlights(req: MineWithOptionsRequest, sentence: String): List<IntRange> {
    val matched = runCatching { AnkiMiningPayload.fromJson(req.payloadJson).matched }
        .getOrNull().orEmpty()
    if (matched.isBlank()) return emptyList()
    val offset = req.baseContext.sentenceOffset
    if (
        offset != null &&
        offset >= 0 &&
        offset + matched.length <= sentence.length &&
        sentence.regionMatches(offset, matched, 0, matched.length)
    ) {
        return listOf(offset until offset + matched.length)
    }
    val index = sentence.indexOf(matched)
    return if (index >= 0) listOf(index until index + matched.length) else emptyList()
}
