package moe.antimony.hoshi.features.live

internal enum class LiveTranscriptPlacement {
    Bottom,
    Side,
}

internal data class LiveBodyLayout(
    val transcriptPlacement: LiveTranscriptPlacement,
    val sideTranscriptExpandedWidthDp: Int,
    val sideTranscriptCollapsedWidthDp: Int,
    val bottomTranscriptHeightFraction: Float,
)

/**
 * Places the transcript on the right side when the Live body area is wide enough for both
 * the lookup pane and a readable transcript column (e.g. unfolded foldables, tablets, and
 * landscape phones), and keeps it stacked at the bottom on narrower portrait screens.
 */
internal fun liveBodyLayoutForWidthDp(widthDp: Int): LiveBodyLayout {
    val placement = if (widthDp >= SideTranscriptMinWidthDp) {
        LiveTranscriptPlacement.Side
    } else {
        LiveTranscriptPlacement.Bottom
    }
    val maxForLookup = (widthDp - SideLookupMinPaneWidthDp).coerceAtLeast(SideTranscriptMinPaneWidthDp)
    val expandedSideWidth = (widthDp * SideTranscriptWidthFraction).toInt()
        .coerceIn(SideTranscriptMinPaneWidthDp, SideTranscriptMaxPaneWidthDp)
        .coerceAtMost(maxForLookup)
    return LiveBodyLayout(
        transcriptPlacement = placement,
        sideTranscriptExpandedWidthDp = expandedSideWidth,
        sideTranscriptCollapsedWidthDp = SideTranscriptCollapsedWidthDp,
        bottomTranscriptHeightFraction = BottomTranscriptHeightFraction,
    )
}

internal const val SideTranscriptMinWidthDp = 600
internal const val SideTranscriptMinPaneWidthDp = 240
internal const val SideTranscriptMaxPaneWidthDp = 400
internal const val SideLookupMinPaneWidthDp = 360
internal const val SideTranscriptCollapsedWidthDp = 48
internal const val SideTranscriptWidthFraction = 0.38f
internal const val BottomTranscriptHeightFraction = 0.4f
