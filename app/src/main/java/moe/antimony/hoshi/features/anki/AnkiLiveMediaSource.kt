package moe.antimony.hoshi.features.anki

import moe.antimony.hoshi.ui.UiText

/**
 * A cue of a Live session (hoshi-bridge): the bridge resolves the media times
 * of `{image}` and `{sentence-audio}` from it.
 */
data class AnkiLiveCueRef(
    val hostId: String,
    val sessionId: String,
    val trackId: String,
    val cueId: Long,
)

/**
 * A picture requested for the merged `{image}` handlebar: a Live animated clip/still
 * ([cue], [animated]) or a local still image ([localPath], e.g. a fetched Live preview or
 * a cropped Photo OCR image) that is attached as-is instead of fetching from Live.
 */
data class AnkiScreenshotRequest(
    val cue: AnkiLiveCueRef? = null,
    val animated: Boolean = false,
    val localPath: String? = null,
)

sealed interface AnkiLiveMediaResult {
    class Success(val bytes: ByteArray, val mimeType: String) : AnkiLiveMediaResult

    data class Failure(val message: UiText) : AnkiLiveMediaResult
}

/** Supplies Live pictures and sentence audio at mine time; failures never block mining. */
interface AnkiLiveMediaSource {
    suspend fun fetchScreenshot(request: AnkiScreenshotRequest): AnkiLiveMediaResult

    suspend fun fetchSentenceAudio(cue: AnkiLiveCueRef): AnkiLiveMediaResult
}

/** The outcome of a mine: whether the note was added, its id when the backend returned one, plus non-blocking media warnings. */
data class AnkiMineResult(
    val added: Boolean,
    val noteId: Long? = null,
    val warnings: List<UiText> = emptyList(),
)
