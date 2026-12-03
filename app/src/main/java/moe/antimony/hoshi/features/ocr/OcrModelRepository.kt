package moe.antimony.hoshi.features.ocr

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import chimahon.local.ocr.LensEngine
import chimahon.ocr.LensClient
import chimahon.ocr.MergeConfig
import chimahon.ocr.OcrLanguage
import chimahon.ocr.OwOCRMerger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

internal enum class OcrEngineMode {
    GOOGLE_LENS,
    OFFLINE_LOCAL,
}

internal sealed interface OcrModelState {
    data object UnsupportedAbi : OcrModelState
    data object NotDownloaded : OcrModelState
    data class Downloading(val progress: Float?) : OcrModelState
    data object Ready : OcrModelState
    data class Error(val message: String) : OcrModelState
}

@Singleton
internal class OcrModelRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val httpClient = OkHttpClient.Builder().followRedirects(true).build()
    private val lensClient = LensClient(httpClient = httpClient)
    private val downloadMutex = Mutex()
    private val ocrMutex = Mutex()
    private var lensEngine: LensEngine? = null

    private val _engineMode = MutableStateFlow(OcrEngineMode.GOOGLE_LENS)
    val engineMode: StateFlow<OcrEngineMode> = _engineMode.asStateFlow()

    private val _modelState = MutableStateFlow(initialState())
    val modelState: StateFlow<OcrModelState> = _modelState.asStateFlow()

    fun setEngineMode(mode: OcrEngineMode) {
        _engineMode.value = mode
        if (mode == OcrEngineMode.OFFLINE_LOCAL) {
            refreshState()
        }
    }

    fun refreshState() {
        if (_modelState.value is OcrModelState.Downloading) return
        _modelState.value = initialState()
    }

    private fun initialState(): OcrModelState {
        val abi = supportedAbi() ?: return OcrModelState.UnsupportedAbi
        return if (isLensInstalled(abi)) OcrModelState.Ready else OcrModelState.NotDownloaded
    }

    private fun supportedAbi(): String? = when {
        "arm64-v8a" in Build.SUPPORTED_ABIS -> "arm64-v8a"
        "armeabi-v7a" in Build.SUPPORTED_ABIS -> "armeabi-v7a"
        else -> null
    }

    private fun requiredLensRelativePaths(abi: String): List<String> = listOf(
        "lots_multiscript_v8_runner.binarypb",
        "lots_multiscript_v8_engine_patched.binarypb",
        "third_party/lens/line_detector/v688492737/gocr_group_rpn_text_detection_config_2024_q4.binarypb",
        "third_party/lens/line_recognition/v678672708/recognizer_jpan.tflite",
        "third_party/lens/line_recognition/v678672708/recognizer_jpan_lm.compact_fst.gz",
        "lib/$abi/liblens_ondevice_engine_base.so",
        "lib/$abi/liblens_ondevice_engine_play_ml.so",
    )

    private fun isLensInstalled(abi: String): Boolean {
        OcrModelBundleInstaller.recover(context.filesDir, OcrModelBundleInstaller.LENS_BUNDLE)
        val root = File(context.filesDir, OcrModelBundleInstaller.LENS_BUNDLE)
        return requiredLensRelativePaths(abi).all { rel ->
            File(root, rel).let { it.isFile && it.length() > 0L }
        }
    }

    suspend fun downloadModels(): Result<Unit> = downloadMutex.withLock {
        val abi = supportedAbi()
            ?: return@withLock Result.failure(IllegalStateException("Unsupported device ABI"))
        if (isLensInstalled(abi)) {
            _modelState.value = OcrModelState.Ready
            return@withLock Result.success(Unit)
        }

        _modelState.value = OcrModelState.Downloading(progress = null)
        withContext(Dispatchers.IO) {
            val tempZip = File.createTempFile("ocr-models-", ".zip", context.cacheDir)
            try {
                val version = resolveLatestReleaseVersion() ?: DEFAULT_MODELS_VERSION
                val url = "$RELEASE_DOWNLOAD_BASE$version/$LENS_ZIP_NAME"
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Hoshi-Reader-Android")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("HTTP ${response.code} downloading OCR models")
                    }
                    val body = response.body
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    val buffer = ByteArray(16 * 1024)
                    body.byteStream().use { input ->
                        FileOutputStream(tempZip).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (totalBytes > 0L) {
                                    _modelState.value = OcrModelState.Downloading(
                                        progress = (downloaded.toFloat() / totalBytes).coerceIn(0f, 1f),
                                    )
                                }
                            }
                        }
                    }
                }
                _modelState.value = OcrModelState.Downloading(progress = null)
                FileInputStream(tempZip).use { input ->
                    OcrModelBundleInstaller.install(
                        input = input,
                        filesDir = context.filesDir,
                        bundle = OcrModelBundleInstaller.LENS_BUNDLE,
                        required = requiredLensRelativePaths(abi),
                    )
                }
                lensEngine = null
                _modelState.value = OcrModelState.Ready
                Result.success(Unit)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to download local OCR models", e)
                val message = e.message?.takeIf { it.isNotBlank() } ?: "Download failed"
                _modelState.value = OcrModelState.Error(message)
                Result.failure(e)
            } finally {
                tempZip.delete()
            }
        }
    }

    suspend fun recognize(bitmap: Bitmap, language: OcrLanguage): List<OcrTextBlock> = ocrMutex.withLock {
        if (_engineMode.value == OcrEngineMode.GOOGLE_LENS) {
            val cloudResult = runCatching {
                lensClient.getDebugOcrData(bitmap = bitmap, language = language)
                    .mergedResults
                    .toOcrTextBlocks(language.bcp47)
            }
            if (cloudResult.isSuccess) {
                return@withLock cloudResult.getOrThrow()
            }
            val abi = supportedAbi()
            if (abi != null && isLensInstalled(abi)) {
                Log.w(TAG, "Cloud Google Lens failed; falling back to offline OCR", cloudResult.exceptionOrNull())
                return@withLock recognizeOfflineLocked(bitmap, language)
            }
            throw cloudResult.exceptionOrNull() ?: IllegalStateException("Google Lens OCR failed")
        }

        val abi = supportedAbi() ?: return@withLock emptyList()
        if (!isLensInstalled(abi)) {
            _modelState.value = OcrModelState.NotDownloaded
            return@withLock emptyList()
        }
        recognizeOfflineLocked(bitmap, language)
    }

    private suspend fun recognizeOfflineLocked(bitmap: Bitmap, language: OcrLanguage): List<OcrTextBlock> =
        withContext(Dispatchers.Default) {
            val engine = lensEngine ?: LensEngine(context.applicationContext).also { lensEngine = it }
            val lines = engine.recognizeBitmap(bitmap)
            if (lines.isEmpty()) return@withContext emptyList()
            val merged = OwOCRMerger.merge(
                engineLines = lines,
                config = MergeConfig(
                    enabled = true,
                    language = language,
                    furiganaFilter = language.isJapanese,
                    imageWidth = bitmap.width.toDouble(),
                    imageHeight = bitmap.height.toDouble(),
                ),
            )
            merged.toOcrTextBlocks(language.bcp47)
        }

    private fun resolveLatestReleaseVersion(): String? = runCatching {
        val request = Request.Builder()
            .url(LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Hoshi-Reader-Android")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@runCatching null
            val body = response.body.string()
            val tag = json.parseToJsonElement(body).jsonObject["tag_name"]?.jsonPrimitive?.contentOrNull
            tag?.removePrefix("v")?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    companion object {
        private const val TAG = "OcrModelRepository"
        private const val DEFAULT_MODELS_VERSION = "2.5"
        private const val LATEST_RELEASE_API =
            "https://api.github.com/repos/Chimahon/chimahon-local-models/releases/latest"
        private const val RELEASE_DOWNLOAD_BASE =
            "https://github.com/Chimahon/chimahon-local-models/releases/download/v"
        private const val LENS_ZIP_NAME = "models.zip"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
