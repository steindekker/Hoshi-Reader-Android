package moe.antimony.hoshi.features.shared

import hoshi.card.jrp.SentenceModelPart
import hoshi.card.pack.EnrichmentPackFormat
import hoshi.card.shared.HoshiSharedData
import java.io.File
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.LocalAudioBindingStore

internal sealed interface ResolvedSharedAsset {
    val assetId: String
    val path: String
    val displayName: String
    val sizeBytes: Long
    val version: String
    val mimeType: String
    val lastModified: Long

    data class LocalFile(
        override val assetId: String,
        override val path: String,
        val file: File,
        override val displayName: String,
        override val sizeBytes: Long,
        override val version: String,
        override val mimeType: String,
        override val lastModified: Long,
    ) : ResolvedSharedAsset

    data class ExternalUri(
        override val assetId: String,
        override val path: String,
        val uri: String,
        override val displayName: String,
        override val sizeBytes: Long,
        override val version: String,
        override val mimeType: String,
        override val lastModified: Long,
    ) : ResolvedSharedAsset
}

internal data class SharedAssetStatusRow(
    val assetId: String,
    val path: String,
    val available: Boolean,
    val sizeBytes: Long,
    val version: String,
    val mimeType: String,
    val lastModified: Long,
)

/**
 * Resolves Hoshi Reader's setup-managed assets on disk for [HoshiSharedDataProvider]. Kept free
 * of Android framework calls so it can be unit-tested directly against a temp directory.
 */
internal class HoshiSharedDataResolver(private val filesDir: File) {
    private val audioBindings = LocalAudioBindingStore(filesDir.resolve("local-audio"))
    private val enrichDir: File get() = File(filesDir, EnrichmentPackFormat.DIRECTORY)

    fun resolveAudio(): ResolvedSharedAsset? {
        val active = runCatching { audioBindings.read()?.active }.getOrNull()
        if (active != null) {
            if (active.uri != null) {
                return ResolvedSharedAsset.ExternalUri(
                    assetId = HoshiSharedData.AssetAudio,
                    path = HoshiSharedData.PathAudio,
                    uri = active.uri,
                    displayName = active.displayName.ifBlank { "android.db" },
                    sizeBytes = active.sizeBytes.coerceAtLeast(0L),
                    version = active.generation,
                    mimeType = HoshiSharedData.MimeSqlite,
                    lastModified = 0L,
                )
            }
            val privateName = active.privateFileName
            if (privateName != null) {
                val file = filesDir.resolve("Audio").resolve(privateName)
                if (isReadableFile(file)) {
                    return ResolvedSharedAsset.LocalFile(
                        assetId = HoshiSharedData.AssetAudio,
                        path = HoshiSharedData.PathAudio,
                        file = file,
                        displayName = active.displayName.ifBlank { file.name },
                        sizeBytes = file.length(),
                        version = active.generation,
                        mimeType = HoshiSharedData.MimeSqlite,
                        lastModified = file.lastModified(),
                    )
                }
            }
            return null
        }

        val legacy = filesDir.resolve(AudioSettings.LocalAudioPath)
        if (!isReadableFile(legacy)) return null
        return ResolvedSharedAsset.LocalFile(
            assetId = HoshiSharedData.AssetAudio,
            path = HoshiSharedData.PathAudio,
            file = legacy,
            displayName = legacy.name,
            sizeBytes = legacy.length(),
            version = fileVersion(legacy),
            mimeType = HoshiSharedData.MimeSqlite,
            lastModified = legacy.lastModified(),
        )
    }

    fun resolveEnrichmentPack(): ResolvedSharedAsset.LocalFile? {
        val file = File(enrichDir, EnrichmentPackFormat.FILE_NAME)
        if (!isReadableFile(file)) return null
        return ResolvedSharedAsset.LocalFile(
            assetId = HoshiSharedData.AssetPack,
            path = HoshiSharedData.PathEnrichPack,
            file = file,
            displayName = file.name,
            sizeBytes = file.length(),
            version = fileVersion(file),
            mimeType = HoshiSharedData.MimeSqlite,
            lastModified = file.lastModified(),
        )
    }

    fun resolveSentencePart(part: SentenceModelPart): ResolvedSharedAsset.LocalFile? {
        val file = File(enrichDir, part.fileName)
        val versionFile = File(enrichDir, part.fileName + ".version")
        if (!isReadableFile(file) || !versionFile.isFile) return null
        val version = runCatching { versionFile.readText().trim() }.getOrNull().orEmpty()
        if (version.isEmpty()) return null
        val (assetId, path, mime) = when (part) {
            SentenceModelPart.Accent -> Triple(
                HoshiSharedData.AssetSentenceAccent,
                HoshiSharedData.PathSentenceAccent,
                HoshiSharedData.MimeSqlite,
            )
            SentenceModelPart.Dictionary -> Triple(
                HoshiSharedData.AssetSentenceDictionary,
                HoshiSharedData.PathSentenceDictionary,
                HoshiSharedData.MimeBinary,
            )
        }
        return ResolvedSharedAsset.LocalFile(
            assetId = assetId,
            path = path,
            file = file,
            displayName = file.name,
            sizeBytes = file.length(),
            version = version,
            mimeType = mime,
            lastModified = file.lastModified(),
        )
    }

    fun statusRows(): List<SharedAssetStatusRow> = listOf(
        statusRow(HoshiSharedData.AssetAudio, HoshiSharedData.PathAudio, HoshiSharedData.MimeSqlite, resolveAudio()),
        statusRow(HoshiSharedData.AssetPack, HoshiSharedData.PathEnrichPack, HoshiSharedData.MimeSqlite, resolveEnrichmentPack()),
        statusRow(
            HoshiSharedData.AssetSentenceAccent,
            HoshiSharedData.PathSentenceAccent,
            HoshiSharedData.MimeSqlite,
            resolveSentencePart(SentenceModelPart.Accent),
        ),
        statusRow(
            HoshiSharedData.AssetSentenceDictionary,
            HoshiSharedData.PathSentenceDictionary,
            HoshiSharedData.MimeBinary,
            resolveSentencePart(SentenceModelPart.Dictionary),
        ),
    )

    private fun statusRow(
        assetId: String,
        path: String,
        defaultMime: String,
        resolved: ResolvedSharedAsset?,
    ): SharedAssetStatusRow = if (resolved != null) {
        SharedAssetStatusRow(
            assetId = assetId,
            path = path,
            available = true,
            sizeBytes = resolved.sizeBytes,
            version = resolved.version,
            mimeType = resolved.mimeType,
            lastModified = resolved.lastModified,
        )
    } else {
        SharedAssetStatusRow(
            assetId = assetId,
            path = path,
            available = false,
            sizeBytes = 0L,
            version = "",
            mimeType = defaultMime,
            lastModified = 0L,
        )
    }

    private fun isReadableFile(file: File): Boolean = file.isFile && file.canRead() && file.length() > 0L

    private fun fileVersion(file: File): String = "${file.length()}:${file.lastModified()}"
}
