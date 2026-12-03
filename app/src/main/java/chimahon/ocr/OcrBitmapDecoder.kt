package chimahon.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.IOException

object OcrBitmapDecoder {
    fun decode(bytes: ByteArray): Bitmap {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: throw IOException("Failed to decode OCR image bytes")
        if (decoded.config == Bitmap.Config.ARGB_8888) {
            return decoded
        }
        val converted = decoded.copy(Bitmap.Config.ARGB_8888, false)
            ?: throw IOException("Failed to convert OCR bitmap to ARGB_8888")
        decoded.recycle()
        return converted
    }
}
