package moe.antimony.hoshi.features.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import chimahon.ocr.OcrLanguage
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

internal const val OCR_PHOTO_MAX_DIMENSION = 1600
private const val OCR_CAPTURES_DIR = "ocr-captures"
private const val OCR_CAPTURE_FILE_NAME = "camera_ocr_capture.jpg"
private const val OCR_CROPS_DIR = "ocr-crops"

internal fun createOcrCaptureFile(context: Context): File {
    val dir = File(context.cacheDir, OCR_CAPTURES_DIR).apply { mkdirs() }
    return File(dir, OCR_CAPTURE_FILE_NAME)
}

internal fun ocrCaptureUri(context: Context, file: File): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

internal fun calculateInSampleSize(srcWidth: Int, srcHeight: Int, maxDimension: Int): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || maxDimension <= 0) return 1
    val longestEdge = maxOf(srcWidth, srcHeight)
    if (longestEdge <= maxDimension) return 1
    var sampleSize = 1
    while (longestEdge / (sampleSize * 2) >= maxDimension) {
        sampleSize *= 2
    }
    return sampleSize
}

internal fun scaleDownFactor(width: Int, height: Int, maxDimension: Int): Float {
    if (width <= 0 || height <= 0 || maxDimension <= 0) return 1f
    val longestEdge = maxOf(width, height)
    if (longestEdge <= maxDimension) return 1f
    return maxDimension.toFloat() / longestEdge
}

internal fun resolveOcrLanguage(languageCode: String): OcrLanguage {
    if (languageCode.isBlank()) return OcrLanguage.JAPANESE
    OcrLanguage.entries.firstOrNull { it.bcp47.equals(languageCode, ignoreCase = true) }
        ?.let { return it }
    OcrLanguage.entries.firstOrNull {
        languageCode.startsWith("${it.bcp47}-", ignoreCase = true)
    }?.let { return it }
    return OcrLanguage.JAPANESE
}

private fun exifOrientationToDegrees(orientation: Int): Int = when (orientation) {
    ExifInterface.ORIENTATION_ROTATE_90 -> 90
    ExifInterface.ORIENTATION_ROTATE_180 -> 180
    ExifInterface.ORIENTATION_ROTATE_270 -> 270
    else -> 0
}

private fun exifRotationDegrees(file: File): Int = runCatching {
    exifOrientationToDegrees(
        ExifInterface(file).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        ),
    )
}.getOrDefault(0)

private fun exifRotationDegrees(context: Context, uri: Uri): Int = runCatching {
    context.contentResolver.openInputStream(uri)?.use { stream ->
        exifOrientationToDegrees(
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            ),
        )
    } ?: 0
}.getOrDefault(0)

internal fun decodeCapture(file: File, maxDimension: Int = OCR_PHOTO_MAX_DIMENSION): Bitmap? {
    if (!file.isFile || file.length() == 0L) return null

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    val options = BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
    return finalizeDecodedBitmap(decoded, maxDimension, exifRotationDegrees(file))
}

internal fun decodePhotoUri(
    context: Context,
    uri: Uri,
    maxDimension: Int = OCR_PHOTO_MAX_DIMENSION,
): Bitmap? {
    // API 28+ ImageDecoder natively handles HEIC/HEIF/AVIF/Ultra-HDR/WebP/JPEG/PNG and EXIF rotation
    // in a single pass without reopening content URIs (some gallery pickers disallow reopening).
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val decoded = runCatching {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val factor = scaleDownFactor(w, h, maxDimension)
                if (factor < 1f) {
                    decoder.setTargetSize(
                        (w * factor).toInt().coerceAtLeast(1),
                        (h * factor).toInt().coerceAtLeast(1),
                    )
                }
            }
        }.onFailure { error ->
            Log.w("OcrPhotoProcessor", "ImageDecoder failed for $uri, falling back to temp copy", error)
        }.getOrNull()
        if (decoded != null) {
            return ensureArgb8888(decoded)
        }
    }

    // Fallback: copy stream once to a temp file so bounds + decode + EXIF work reliably.
    val tempFile = File(context.cacheDir, "ocr-captures/gallery_pick_temp.img").apply {
        parentFile?.mkdirs()
    }
    return try {
        val copied = context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tempFile).use { output -> input.copyTo(output) }
            true
        } ?: false
        if (!copied) null else decodeCapture(tempFile, maxDimension)
    } catch (e: Exception) {
        Log.w("OcrPhotoProcessor", "Failed to decode gallery URI $uri", e)
        null
    } finally {
        tempFile.delete()
    }
}

private fun ensureArgb8888(bitmap: Bitmap): Bitmap {
    if (bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
    val converted = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return bitmap
    bitmap.recycle()
    return converted
}

private fun finalizeDecodedBitmap(
    decoded: Bitmap,
    maxDimension: Int,
    rotationDegrees: Int,
): Bitmap {
    val factor = scaleDownFactor(decoded.width, decoded.height, maxDimension)
    val scaled = if (factor < 1f) {
        val width = (decoded.width * factor).toInt().coerceAtLeast(1)
        val height = (decoded.height * factor).toInt().coerceAtLeast(1)
        decoded.scale(width, height)
    } else {
        decoded
    }
    if (scaled !== decoded) decoded.recycle()

    val rotated = applyExifRotation(scaled, rotationDegrees)
    if (rotated.config == Bitmap.Config.ARGB_8888) return rotated
    val converted = rotated.copy(Bitmap.Config.ARGB_8888, false) ?: return rotated
    rotated.recycle()
    return converted
}

private fun applyExifRotation(bitmap: Bitmap, degrees: Int): Bitmap {
    val normalized = ((degrees % 360) + 360) % 360
    if (normalized == 0) return bitmap
    val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (rotated !== bitmap) bitmap.recycle()
    return rotated
}

/** Where a `ContentScale.Fit` image lands inside its canvas, in canvas pixels. */
internal data class FittedImageRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

internal fun fitImageRect(
    imgWidth: Int,
    imgHeight: Int,
    canvasWidth: Float,
    canvasHeight: Float,
): FittedImageRect {
    if (imgWidth <= 0 || imgHeight <= 0 || canvasWidth <= 0f || canvasHeight <= 0f) {
        return FittedImageRect(0f, 0f, maxOf(canvasWidth, 0f), maxOf(canvasHeight, 0f))
    }
    val scale = min(canvasWidth / imgWidth, canvasHeight / imgHeight)
    val width = imgWidth * scale
    val height = imgHeight * scale
    return FittedImageRect(
        left = (canvasWidth - width) / 2f,
        top = (canvasHeight - height) / 2f,
        width = width,
        height = height,
    )
}

/**
 * Re-normalizes image-relative OCR blocks into canvas-relative ones so they line up with a
 * `ContentScale.Fit` image. Drops blocks that collapse to zero area.
 */
internal fun remapBlocksToCanvas(
    blocks: List<OcrTextBlock>,
    rect: FittedImageRect,
    canvasWidth: Float,
    canvasHeight: Float,
): List<OcrTextBlock> {
    if (canvasWidth <= 0f || canvasHeight <= 0f) return blocks
    val toCanvasX = { x: Float -> (rect.left + x * rect.width) / canvasWidth }
    val toCanvasY = { y: Float -> (rect.top + y * rect.height) / canvasHeight }
    return blocks.mapNotNull { block ->
        val xmin = toCanvasX(block.xmin)
        val ymin = toCanvasY(block.ymin)
        val xmax = toCanvasX(block.xmax)
        val ymax = toCanvasY(block.ymax)
        if (xmax <= xmin || ymax <= ymin) return@mapNotNull null
        block.copy(
            xmin = xmin,
            ymin = ymin,
            xmax = xmax,
            ymax = ymax,
            lineGeometries = block.lineGeometries?.map { geo ->
                OcrLineGeometry(
                    xmin = toCanvasX(geo.xmin),
                    ymin = toCanvasY(geo.ymin),
                    xmax = toCanvasX(geo.xmax),
                    ymax = toCanvasY(geo.ymax),
                    rotation = geo.rotation,
                )
            },
        )
    }
}

internal data class NormalizedCropRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

/**
 * Computes a normalized crop box centered around an anchor block in image coordinates,
 * preserving the requested pixel aspect ratio and clamping cleanly inside `[0, 1]`.
 */
internal fun computeCropAroundAnchor(
    imageWidth: Int,
    imageHeight: Int,
    anchorLeftPx: Float,
    anchorTopPx: Float,
    anchorWidthPx: Float,
    anchorHeightPx: Float,
    aspectX: Int = 16,
    aspectY: Int = 9,
    paddingFactor: Float = 1.6f,
): NormalizedCropRect {
    val bw = imageWidth.toFloat().coerceAtLeast(1f)
    val bh = imageHeight.toFloat().coerceAtLeast(1f)
    val cx = ((anchorLeftPx + anchorWidthPx / 2f) / bw).coerceIn(0f, 1f)
    val cy = ((anchorTopPx + anchorHeightPx / 2f) / bh).coerceIn(0f, 1f)
    val textW = (anchorWidthPx / bw * paddingFactor).coerceAtLeast(0.01f)
    val textH = (anchorHeightPx / bh * paddingFactor).coerceAtLeast(0.01f)

    val pixelRatio = if (aspectY > 0) aspectX.toFloat() / aspectY.toFloat() else 1f
    val normRatio = pixelRatio * bh / bw
    var cropW: Float
    var cropH: Float
    if (textW / textH > normRatio) {
        cropH = textH
        cropW = textH * normRatio
    } else {
        cropW = textW
        cropH = textW / normRatio
    }

    val minSize = 0.25f
    val maxSize = 0.85f
    if (cropW < minSize || cropH < minSize) {
        val scale = minSize / minOf(cropW, cropH).coerceAtLeast(0.001f)
        cropW *= scale
        cropH *= scale
    }
    if (cropW > maxSize || cropH > maxSize) {
        val scale = maxSize / maxOf(cropW, cropH)
        cropW *= scale
        cropH *= scale
    }

    val maxHalfW = minOf(cx, 1f - cx)
    val maxHalfH = minOf(cy, 1f - cy)
    var halfW = cropW / 2f
    var halfH = cropH / 2f
    if (halfW > maxHalfW) {
        halfW = maxHalfW
        halfH = halfW / normRatio
    }
    if (halfH > maxHalfH) {
        halfH = maxHalfH
        halfW = halfH * normRatio
    }
    halfW = halfW.coerceAtMost(maxHalfW)
    halfH = halfH.coerceAtMost(maxHalfH)

    return NormalizedCropRect(
        left = (cx - halfW).coerceAtLeast(0f),
        top = (cy - halfH).coerceAtLeast(0f),
        right = (cx + halfW).coerceAtMost(1f),
        bottom = (cy + halfH).coerceAtMost(1f),
    )
}

internal fun cropBitmapAroundBlock(bitmap: Bitmap, imageSpaceBlock: OcrTextBlock): Bitmap {
    val w = bitmap.width
    val h = bitmap.height
    val aspectX = if (imageSpaceBlock.vertical) 4 else 16
    val aspectY = if (imageSpaceBlock.vertical) 3 else 9
    val rect = computeCropAroundAnchor(
        imageWidth = w,
        imageHeight = h,
        anchorLeftPx = imageSpaceBlock.xmin * w,
        anchorTopPx = imageSpaceBlock.ymin * h,
        anchorWidthPx = (imageSpaceBlock.xmax - imageSpaceBlock.xmin) * w,
        anchorHeightPx = (imageSpaceBlock.ymax - imageSpaceBlock.ymin) * h,
        aspectX = aspectX,
        aspectY = aspectY,
    )
    val x = (rect.left * w).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
    val y = (rect.top * h).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
    val r = (rect.right * w).toInt().coerceIn((x + 1).coerceAtMost(w), w)
    val b = (rect.bottom * h).toInt().coerceIn((y + 1).coerceAtMost(h), h)
    return Bitmap.createBitmap(bitmap, x, y, (r - x).coerceAtLeast(1), (b - y).coerceAtLeast(1))
}

internal fun saveCroppedBlockImage(
    context: Context,
    bitmap: Bitmap,
    imageSpaceBlock: OcrTextBlock,
): File? = runCatching {
    val dir = File(context.cacheDir, OCR_CROPS_DIR).apply { mkdirs() }
    dir.listFiles()?.forEach { it.delete() }
    val cropped = cropBitmapAroundBlock(bitmap, imageSpaceBlock)
    try {
        val outFile = File(dir, "ocr_crop_${System.currentTimeMillis()}.jpg")
        FileOutputStream(outFile).use { stream ->
            cropped.compress(Bitmap.CompressFormat.JPEG, 88, stream)
        }
        outFile
    } finally {
        if (cropped !== bitmap) cropped.recycle()
    }
}.getOrNull()
