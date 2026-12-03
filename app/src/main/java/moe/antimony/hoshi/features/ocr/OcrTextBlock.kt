package moe.antimony.hoshi.features.ocr

import chimahon.ocr.OcrCharacterLine
import chimahon.ocr.OcrHitTester
import chimahon.ocr.OcrResult
import chimahon.ocr.extractOcrLookupText
import chimahon.ocr.isOcrLookupStartChar

/**
 * Represents an OCR-detected text block in normalized coordinates (0.0–1.0).
 */
internal data class OcrTextBlock(
    val xmin: Float,
    val ymin: Float,
    val xmax: Float,
    val ymax: Float,
    val lines: List<String>,
    val vertical: Boolean = false,
    val lineGeometries: List<OcrLineGeometry>? = null,
    val language: String = "",
)

/** Geometry for an individual line within an [OcrTextBlock]. */
internal data class OcrLineGeometry(
    val xmin: Float,
    val ymin: Float,
    val xmax: Float,
    val ymax: Float,
    val rotation: Float = 0f,
)

internal val OcrTextBlock.fullText: String
    get() = lines.joinToString("")

internal val OcrTextBlock.orderedFullText: String
    get() = orderedLineIndices().joinToString("") { index -> lines[index] }

internal fun OcrTextBlock.toOrderedOffset(rawOffset: Int): Int {
    if (fullText.isEmpty()) return 0
    if (rawOffset >= fullText.length) return orderedFullText.length

    val safeRawOffset = rawOffset.coerceIn(0, fullText.length)
    var rawLineStart = 0
    var rawLineIndex = lines.lastIndex
    var offsetInLine = 0

    for (i in lines.indices) {
        val lineLength = lines[i].length
        val rawLineEnd = rawLineStart + lineLength
        if (safeRawOffset < rawLineEnd) {
            rawLineIndex = i
            offsetInLine = (safeRawOffset - rawLineStart).coerceIn(0, lineLength)
            break
        }
        rawLineStart = rawLineEnd
    }

    val orderedIndices = orderedLineIndices()
    val orderedLineStart = orderedIndices
        .takeWhile { it != rawLineIndex }
        .sumOf { lines[it].length }

    return (orderedLineStart + offsetInLine).coerceIn(0, orderedFullText.length)
}

internal fun OcrTextBlock.orderedLineIndices(): List<Int> {
    val geometries = lineGeometries
    if (lines.size <= 1 || geometries == null || geometries.size != lines.size) {
        return lines.indices.toList()
    }
    return if (vertical) {
        lines.indices.sortedWith(
            compareByDescending<Int> { geometries[it].centerX }
                .thenBy { geometries[it].ymin },
        )
    } else {
        lines.indices.sortedWith(
            compareBy<Int> { geometries[it].centerY }
                .thenBy { geometries[it].xmin },
        )
    }
}

private val OcrLineGeometry.centerX: Float
    get() = (xmin + xmax) / 2f

private val OcrLineGeometry.centerY: Float
    get() = (ymin + ymax) / 2f

internal fun isLookupStartChar(char: Char): Boolean = isOcrLookupStartChar(char)

internal fun extractOcrLookupString(text: String, start: Int): String = extractOcrLookupText(text, start)

internal fun List<OcrResult>.toOcrTextBlocks(language: String): List<OcrTextBlock> =
    mapNotNull { result ->
        val bbox = result.tightBoundingBox
        val xmin = bbox.x.toFloat().coerceIn(0f, 1f)
        val ymin = bbox.y.toFloat().coerceIn(0f, 1f)
        val xmax = (bbox.x + bbox.width).toFloat().coerceIn(0f, 1f)
        val ymax = (bbox.y + bbox.height).toFloat().coerceIn(0f, 1f)
        val lines = result.text.split("\n")

        if (xmax <= xmin || ymax <= ymin || result.text.isBlank()) {
            null
        } else {
            OcrTextBlock(
                xmin = xmin,
                ymin = ymin,
                xmax = xmax,
                ymax = ymax,
                lines = lines,
                vertical = result.forcedOrientation == "vertical",
                lineGeometries = result.constituentBoxes?.map { lineBox ->
                    OcrLineGeometry(
                        xmin = lineBox.x.toFloat().coerceIn(0f, 1f),
                        ymin = lineBox.y.toFloat().coerceIn(0f, 1f),
                        xmax = (lineBox.x + lineBox.width).toFloat().coerceIn(0f, 1f),
                        ymax = (lineBox.y + lineBox.height).toFloat().coerceIn(0f, 1f),
                        rotation = (lineBox.rotation ?: 0.0).toFloat(),
                    )
                },
                language = language,
            )
        }
    }

internal fun OcrTextBlock.lineHit(tapX: Float, tapY: Float, width: Float, height: Float) =
    lineGeometries?.takeIf { it.size == lines.size }?.let { geometries ->
        var offset = 0
        val characterLines = geometries.mapIndexed { index, geo ->
            OcrCharacterLine(
                value = index,
                text = lines[index],
                textOffset = offset,
                left = geo.xmin * width,
                top = geo.ymin * height,
                right = geo.xmax * width,
                bottom = geo.ymax * height,
                rotation = geo.rotation,
                vertical = OcrHitTester.isLineVertical(
                    vertical,
                    geo.xmin * width,
                    geo.ymin * height,
                    geo.xmax * width,
                    geo.ymax * height,
                ),
            ).also { offset += lines[index].length }
        }
        OcrHitTester.hitLines(characterLines, tapX * width, tapY * height)
    }

internal fun OcrTextBlock.charOffsetAt(tapX: Float, tapY: Float, width: Float = 1f, height: Float = 1f): Int {
    if (fullText.isEmpty()) return 0
    lineHit(tapX, tapY, width, height)?.let { return it.textOffset }
    val blockWidth = (xmax - xmin).coerceAtLeast(0.001f)
    val blockHeight = (ymax - ymin).coerceAtLeast(0.001f)
    val localX = (tapX - xmin).coerceIn(0f, blockWidth)
    val localY = (tapY - ymin).coerceIn(0f, blockHeight)
    return uniformCharOffset(this, localX * width, localY * height, blockWidth * width, blockHeight * height)
        .coerceIn(0, fullText.lastIndex.coerceAtLeast(0))
}

internal fun uniformCharOffset(
    block: OcrTextBlock,
    localX: Float,
    localY: Float,
    screenW: Float,
    screenH: Float,
): Int {
    if (block.vertical) {
        val columns = block.lines.ifEmpty { listOf(block.fullText) }
        if (columns.isEmpty()) return 0

        val columnWidth = (screenW / columns.size.coerceAtLeast(1)).coerceAtLeast(1f)
        val maxChars = columns.maxOfOrNull { it.length }?.coerceAtLeast(1) ?: 1
        val rowHeight = (screenH / maxChars).coerceAtLeast(1f)
        val contentTop = (screenH - rowHeight * maxChars) / 2f

        val fromRight = (screenW - localX).coerceIn(0f, screenW)
        val columnIndex = (fromRight / columnWidth)
            .toInt()
            .coerceIn(0, columns.lastIndex)

        val columnText = columns[columnIndex]
        val charsInColumn = columnText.length.coerceAtLeast(1)
        val yInColumn = (localY - contentTop)
            .coerceIn(0f, (rowHeight * charsInColumn - 0.001f).coerceAtLeast(0f))
        val charIndex = (yInColumn / rowHeight)
            .toInt()
            .coerceIn(0, charsInColumn - 1)

        return columns.take(columnIndex).sumOf { it.length } + charIndex
    }

    val lineCount = block.lines.size.coerceAtLeast(1)
    val lineIndex = (localY / (screenH / lineCount))
        .toInt()
        .coerceIn(0, lineCount - 1)
    val line = block.lines[lineIndex]
    if (line.isEmpty()) return block.lines.take(lineIndex).sumOf { it.length }
    val charIndex = (localX / (screenW / line.length.coerceAtLeast(1)))
        .toInt()
        .coerceIn(0, line.length - 1)
    return block.lines.take(lineIndex).sumOf { it.length } + charIndex
}
