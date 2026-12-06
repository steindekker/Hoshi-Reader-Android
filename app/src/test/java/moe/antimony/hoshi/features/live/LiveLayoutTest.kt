package moe.antimony.hoshi.features.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLayoutTest {
    @Test
    fun narrowScreensPlaceTranscriptAtBottom() {
        for (width in listOf(320, 360, 412, 599)) {
            val layout = liveBodyLayoutForWidthDp(width)
            assertEquals("width=$width", LiveTranscriptPlacement.Bottom, layout.transcriptPlacement)
        }
    }

    @Test
    fun wideScreensPlaceTranscriptOnSideWithBalancedPanes() {
        val minimumWide = liveBodyLayoutForWidthDp(600)
        assertEquals(LiveTranscriptPlacement.Side, minimumWide.transcriptPlacement)
        assertEquals(240, minimumWide.sideTranscriptExpandedWidthDp)
        assertEquals(360, 600 - minimumWide.sideTranscriptExpandedWidthDp)

        // Unfolded foldable (landscape body width after navigation rail).
        val foldLandscape = liveBodyLayoutForWidthDp(760)
        assertEquals(LiveTranscriptPlacement.Side, foldLandscape.transcriptPlacement)
        assertTrue(foldLandscape.sideTranscriptExpandedWidthDp in 240..400)
        assertTrue(760 - foldLandscape.sideTranscriptExpandedWidthDp >= SideLookupMinPaneWidthDp)

        // Large tablet caps transcript width so the lookup pane gets the extra room.
        val tablet = liveBodyLayoutForWidthDp(1200)
        assertEquals(LiveTranscriptPlacement.Side, tablet.transcriptPlacement)
        assertEquals(SideTranscriptMaxPaneWidthDp, tablet.sideTranscriptExpandedWidthDp)
    }
}
