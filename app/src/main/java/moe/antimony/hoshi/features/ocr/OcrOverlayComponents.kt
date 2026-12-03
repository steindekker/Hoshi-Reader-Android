package moe.antimony.hoshi.features.ocr

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import chimahon.ocr.OcrHitTester
import chimahon.ocr.OcrNormalizedBounds

internal data class OcrSelection(
    val blockIndex: Int,
    val canvasBlock: OcrTextBlock,
    val lookupString: String,
    val sentence: String,
    val sentenceOffset: Int,
    val anchorX: Float,
    val anchorY: Float,
    val anchorWidth: Float,
    val anchorHeight: Float,
)

private val BoxBorderColor = Color(0, 170, 255, 180)

@Composable
internal fun OcrBlockCanvas(
    blocks: List<OcrTextBlock>,
    activeBlockIndex: Int?,
    activeMatchCount: Int,
    activeMatchOffset: Int,
    selection: OcrSelection?,
    onBlockTapped: (blockIndex: Int, block: OcrTextBlock, tapX: Float, tapY: Float) -> Unit,
    onEmptyTap: () -> Unit,
    modifier: Modifier = Modifier,
    showBoxes: Boolean = true,
) {
    val highlightColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
    val currentOnBlockTapped by rememberUpdatedState(onBlockTapped)
    val currentOnEmptyTap by rememberUpdatedState(onEmptyTap)

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(blocks) {
                detectTapGestures { offset ->
                    val x = offset.x / size.width
                    val y = offset.y / size.height
                    val tappedByLine = blocks.mapIndexedNotNull { index, block ->
                        block.lineHit(x, y, size.width.toFloat(), size.height.toFloat())
                            ?.let { Triple(index, block, it.distance) }
                    }.minByOrNull { it.third }
                    val tappedIndex = tappedByLine?.first ?: run {
                        val fallback = OcrHitTester.findBlock(blocks, x, y, 1f, 1f) {
                            OcrNormalizedBounds(it.xmin, it.ymin, it.xmax, it.ymax)
                        }
                        if (fallback == null) null else blocks.indexOf(fallback).takeIf { it >= 0 }
                    }
                    if (tappedIndex == null) {
                        currentOnEmptyTap()
                    } else {
                        val tapX = (offset.x / size.width).coerceIn(0f, 1f)
                        val tapY = (offset.y / size.height).coerceIn(0f, 1f)
                        currentOnBlockTapped(tappedIndex, blocks[tappedIndex], tapX, tapY)
                    }
                }
            },
    ) {
        blocks.forEachIndexed { index, block ->
            val isActive = index == activeBlockIndex
            val geometries = block.lineGeometries
            if (geometries != null && geometries.size == block.lines.size) {
                geometries.forEachIndexed { geoIndex, geo ->
                    rotate(
                        geo.rotation,
                        Offset((geo.xmin + geo.xmax) / 2f * size.width, (geo.ymin + geo.ymax) / 2f * size.height),
                    ) {
                        if (showBoxes) drawBlockLine(geo, isActive)
                        if (isActive && activeMatchCount > 0 && selection != null) {
                            drawMatchHighlight(
                                block = block,
                                geo = geo,
                                geoIndex = geoIndex,
                                activeMatchCount = activeMatchCount,
                                activeMatchOffset = activeMatchOffset,
                                selection = selection,
                                highlightColor = highlightColor,
                            )
                        }
                    }
                }
            } else if (showBoxes) {
                drawBlockRect(block, isActive)
            }
        }
    }
}

private fun DrawScope.drawBlockLine(
    geo: OcrLineGeometry,
    isActive: Boolean,
) {
    val left = geo.xmin * size.width
    val top = geo.ymin * size.height
    val w = (geo.xmax - geo.xmin).coerceAtLeast(0.001f) * size.width
    val h = (geo.ymax - geo.ymin).coerceAtLeast(0.001f) * size.height
    drawRect(
        color = if (isActive) Color.White.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.10f),
        topLeft = Offset(left, top),
        size = Size(w, h),
    )
    drawRect(
        color = BoxBorderColor,
        topLeft = Offset(left, top),
        size = Size(w, h),
        style = Stroke(width = if (isActive) 2.dp.toPx() else 1.dp.toPx()),
    )
}

private fun DrawScope.drawBlockRect(
    block: OcrTextBlock,
    isActive: Boolean,
) {
    val left = block.xmin * size.width
    val top = block.ymin * size.height
    val blockSize = Size(
        width = (block.xmax - block.xmin) * size.width,
        height = (block.ymax - block.ymin) * size.height,
    )
    drawRect(
        color = if (isActive) Color.White.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.10f),
        topLeft = Offset(left, top),
        size = blockSize,
    )
    drawRect(
        color = BoxBorderColor,
        topLeft = Offset(left, top),
        size = blockSize,
        style = Stroke(width = if (isActive) 2.dp.toPx() else 1.dp.toPx()),
    )
}

private fun DrawScope.drawMatchHighlight(
    block: OcrTextBlock,
    geo: OcrLineGeometry,
    geoIndex: Int,
    activeMatchCount: Int,
    activeMatchOffset: Int,
    selection: OcrSelection,
    highlightColor: Color,
) {
    val orderedIndices = block.orderedLineIndices()
    val orderedSentence = orderedIndices.joinToString("") { block.lines[it] }
    val lineOrder = if (selection.sentence == orderedSentence) orderedIndices else block.lines.indices.toList()

    var accumulated = 0
    for (i in lineOrder) {
        val lineLen = block.lines[i].length
        val lineEnd = accumulated + lineLen
        val absStart = selection.sentenceOffset + activeMatchOffset
        val absEnd = absStart + activeMatchCount
        if (absStart < lineEnd && absEnd > accumulated && i == geoIndex) {
            val overlapL = maxOf(absStart, accumulated)
            val overlapR = minOf(absEnd, lineEnd)
            val startFrac = (overlapL - accumulated).toFloat() / lineLen.coerceAtLeast(1)
            val endFrac = (overlapR - accumulated).toFloat() / lineLen.coerceAtLeast(1)

            val left = geo.xmin * size.width
            val top = geo.ymin * size.height
            val w = (geo.xmax - geo.xmin).coerceAtLeast(0.001f) * size.width
            val h = (geo.ymax - geo.ymin).coerceAtLeast(0.001f) * size.height

            if (OcrHitTester.isLineVertical(block.vertical, left, top, left + w, top + h)) {
                drawRect(
                    color = highlightColor,
                    topLeft = Offset(left, top + h * startFrac),
                    size = Size(w, h * (endFrac - startFrac)),
                )
            } else {
                drawRect(
                    color = highlightColor,
                    topLeft = Offset(left + w * startFrac, top),
                    size = Size(w * (endFrac - startFrac), h),
                )
            }
            return
        }
        accumulated = lineEnd
    }
}

@Composable
internal fun OcrStatusOverlay(
    isLoading: Boolean,
    error: String?,
    loadingText: String,
    modifier: Modifier = Modifier,
) {
    if (!isLoading && error == null) return
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        tonalElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(loadingText)
            } else {
                Text(error.orEmpty())
            }
        }
    }
}
