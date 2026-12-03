package moe.antimony.hoshi.features.ocr

import chimahon.ocr.EngineLine
import chimahon.ocr.MergeConfig
import chimahon.ocr.NormalizedBBox
import chimahon.ocr.OcrLanguage
import chimahon.ocr.OwOCRMerger
import chimahon.ocr.WritingDirection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrPhotoProcessorTest {

    @Test
    fun sampleSizeAndScaleDownKeepLongestEdgeWithinCap() {
        assertEquals(1, calculateInSampleSize(1600, 1200, 1600))
        assertEquals(2, calculateInSampleSize(4000, 3000, 1600))
        assertEquals(4, calculateInSampleSize(8000, 6000, 1600))
        assertEquals(1f, scaleDownFactor(1200, 1600, 1600), 1e-5f)
        assertEquals(0.5f, scaleDownFactor(3200, 1600, 1600), 1e-5f)
    }

    @Test
    fun resolveOcrLanguageMatchesExactAndRegionCodes() {
        assertEquals(OcrLanguage.JAPANESE, resolveOcrLanguage("ja"))
        assertEquals(OcrLanguage.JAPANESE, resolveOcrLanguage("ja-JP"))
        assertEquals(OcrLanguage.CHINESE, resolveOcrLanguage("zh-CN"))
        assertEquals(OcrLanguage.KOREAN, resolveOcrLanguage("ko-KR"))
        assertEquals(OcrLanguage.JAPANESE, resolveOcrLanguage(""))
        assertEquals(OcrLanguage.JAPANESE, resolveOcrLanguage("unknown"))
    }

    @Test
    fun fitImageRectAndRemapBlocksAlignNormalizedCoordinates() {
        val rect = fitImageRect(imgWidth = 1000, imgHeight = 500, canvasWidth = 1000f, canvasHeight = 1000f)
        assertEquals(0f, rect.left, 1e-3f)
        assertEquals(250f, rect.top, 1e-3f)
        assertEquals(1000f, rect.width, 1e-3f)
        assertEquals(500f, rect.height, 1e-3f)

        val block = OcrTextBlock(
            xmin = 0.2f,
            ymin = 0.2f,
            xmax = 0.8f,
            ymax = 0.6f,
            lines = listOf("本を読む"),
            lineGeometries = listOf(OcrLineGeometry(0.2f, 0.2f, 0.8f, 0.6f)),
        )
        val remapped = remapBlocksToCanvas(listOf(block), rect, canvasWidth = 1000f, canvasHeight = 1000f)
        assertEquals(1, remapped.size)
        assertEquals(0.2f, remapped[0].xmin, 1e-4f)
        assertEquals(0.35f, remapped[0].ymin, 1e-4f)
        assertEquals(0.8f, remapped[0].xmax, 1e-4f)
        assertEquals(0.55f, remapped[0].ymax, 1e-4f)
    }

    @Test
    fun computeCropAroundAnchorStaysWithinUnitSquare() {
        val crop = computeCropAroundAnchor(
            imageWidth = 1600,
            imageHeight = 1200,
            anchorLeftPx = 10f,
            anchorTopPx = 10f,
            anchorWidthPx = 200f,
            anchorHeightPx = 60f,
            aspectX = 16,
            aspectY = 9,
        )
        assertTrue(crop.left >= 0f && crop.top >= 0f)
        assertTrue(crop.right <= 1f && crop.bottom <= 1f)
        assertTrue(crop.right > crop.left && crop.bottom > crop.top)
    }

    @Test
    fun verticalBlockOrdersRightToLeftAndMapsOffsets() {
        val block = OcrTextBlock(
            xmin = 0.2f,
            ymin = 0.1f,
            xmax = 0.6f,
            ymax = 0.9f,
            lines = listOf("読む", "本を"),
            vertical = true,
            lineGeometries = listOf(
                OcrLineGeometry(0.2f, 0.1f, 0.35f, 0.9f), // left column
                OcrLineGeometry(0.45f, 0.1f, 0.6f, 0.9f), // right column (read first!)
            ),
        )
        assertEquals("本を読む", block.orderedFullText)
        // Raw offset 0 ("読" in left column) -> ordered offset 2
        assertEquals(2, block.toOrderedOffset(0))
        // Raw offset 2 ("本" in right column) -> ordered offset 0
        assertEquals(0, block.toOrderedOffset(2))
        assertTrue(isLookupStartChar('本'))
        assertFalse(isLookupStartChar('。'))
        assertEquals("本を読む", extractOcrLookupString("「本を読む。」", 1))
    }

    @Test
    fun owoCrmergerGroupsJapaneseVerticalLines() {
        val rightCol = EngineLine(
            text = "吾輩は",
            bbox = NormalizedBBox(0.60, 0.20, 0.66, 0.50),
            writingDirection = WritingDirection.TTB,
            language = OcrLanguage.JAPANESE,
        )
        val leftCol = EngineLine(
            text = "猫である",
            bbox = NormalizedBBox(0.52, 0.20, 0.58, 0.56),
            writingDirection = WritingDirection.TTB,
            language = OcrLanguage.JAPANESE,
        )
        val merged = OwOCRMerger.merge(
            engineLines = listOf(leftCol, rightCol),
            config = MergeConfig(language = OcrLanguage.JAPANESE, imageWidth = 1000.0, imageHeight = 1400.0),
        )
        assertEquals(1, merged.size)
        assertEquals("vertical", merged[0].forcedOrientation)
        val blocks = merged.toOcrTextBlocks("ja")
        assertEquals(1, blocks.size)
        assertEquals("吾輩は猫である", blocks[0].orderedFullText)
    }

    @Test
    fun modelBundleInstallerExtractsAtomicallyAndRejectsUnsafeEntries() {
        val tempRoot = Files.createTempDirectory("ocr-bundle-test").toFile()
        try {
            val validZip = buildZip(
                mapOf(
                    "screenai_models/model.bin" to byteArrayOf(1, 2, 3),
                    "screenai_models/lib/arm64-v8a/lib.so" to byteArrayOf(4, 5),
                ),
            )
            OcrModelBundleInstaller.install(
                input = ByteArrayInputStream(validZip),
                filesDir = tempRoot,
                bundle = OcrModelBundleInstaller.LENS_BUNDLE,
                required = listOf("model.bin", "lib/arm64-v8a/lib.so"),
            )
            assertTrue(File(tempRoot, "screenai_models/model.bin").isFile)

            val unsafeZip = buildZip(mapOf("screenai_models/../evil.txt" to byteArrayOf(9)))
            val failed = runCatching {
                OcrModelBundleInstaller.install(
                    input = ByteArrayInputStream(unsafeZip),
                    filesDir = tempRoot,
                    bundle = OcrModelBundleInstaller.LENS_BUNDLE,
                    required = listOf("model.bin"),
                )
            }
            assertTrue(failed.isFailure)
            // Original valid installation must remain intact.
            assertTrue(File(tempRoot, "screenai_models/model.bin").isFile)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
