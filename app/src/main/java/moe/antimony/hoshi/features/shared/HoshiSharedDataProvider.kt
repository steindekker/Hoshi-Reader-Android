package moe.antimony.hoshi.features.shared

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.net.toUri
import hoshi.card.jrp.SentenceModelPart
import hoshi.card.shared.HoshiSharedData
import java.io.FileNotFoundException

/**
 * Signature-protected, read-only ContentProvider exposing Hoshi Reader's setup-managed assets
 * (offline word-audio SQLite DB, hoshi-card enrichment pack, and JRP sentence pitch model) so
 * sibling apps signed with the same keystore (such as Chimahon) can open them in place via
 * [ParcelFileDescriptor] without copying.
 */
class HoshiSharedDataProvider : ContentProvider() {
    private lateinit var authority: String
    private lateinit var uriMatcher: UriMatcher
    private lateinit var resolver: HoshiSharedDataResolver

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        authority = HoshiSharedData.authorityFor(ctx.packageName)
        resolver = HoshiSharedDataResolver(ctx.filesDir)
        uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(authority, HoshiSharedData.PathStatus, CODE_STATUS)
            addURI(authority, HoshiSharedData.PathAudio, CODE_AUDIO)
            addURI(authority, HoshiSharedData.PathEnrichPack, CODE_PACK)
            addURI(authority, HoshiSharedData.PathSentenceAccent, CODE_ACCENT)
            addURI(authority, HoshiSharedData.PathSentenceDictionary, CODE_DICTIONARY)
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val match = uriMatcher.match(uri)
        if (match == CODE_STATUS) {
            val cursor = MatrixCursor(HoshiSharedData.StatusColumns)
            for (row in resolver.statusRows()) {
                cursor.addRow(
                    arrayOf<Any>(
                        row.assetId,
                        if (row.available) 1 else 0,
                        row.sizeBytes,
                        row.version,
                        row.mimeType,
                        HoshiSharedData.uriString(authority, row.path),
                        row.lastModified,
                    ),
                )
            }
            return cursor
        }

        val asset = resolveAsset(match) ?: return null
        val columns = projection?.takeIf { it.isNotEmpty() } ?: DEFAULT_OPENABLE_COLUMNS
        val cursor = MatrixCursor(columns, 1)
        val values = arrayOfNulls<Any>(columns.size)
        for (i in columns.indices) {
            values[i] = when (columns[i]) {
                OpenableColumns.DISPLAY_NAME -> asset.displayName
                OpenableColumns.SIZE -> asset.sizeBytes
                HoshiSharedData.ColVersion -> asset.version
                HoshiSharedData.ColMimeType -> asset.mimeType
                else -> null
            }
        }
        cursor.addRow(values)
        return cursor
    }

    override fun getType(uri: Uri): String? = when (uriMatcher.match(uri)) {
        CODE_STATUS -> HoshiSharedData.MimeStatusDir
        CODE_AUDIO, CODE_PACK, CODE_ACCENT -> HoshiSharedData.MimeSqlite
        CODE_DICTIONARY -> HoshiSharedData.MimeBinary
        else -> null
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireReadOnlyMode(mode)
        val asset = resolveAsset(uriMatcher.match(uri))
            ?: throw FileNotFoundException("Shared asset not available: $uri")
        return when (asset) {
            is ResolvedSharedAsset.LocalFile ->
                ParcelFileDescriptor.open(asset.file, ParcelFileDescriptor.MODE_READ_ONLY)
            is ResolvedSharedAsset.ExternalUri -> {
                val ctx = context ?: throw FileNotFoundException("Provider has no context")
                ctx.contentResolver.openFileDescriptor(asset.uri.toUri(), "r")
                    ?: throw FileNotFoundException("External audio descriptor unavailable: $uri")
            }
        }
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
        requireReadOnlyMode(mode)
        val asset = resolveAsset(uriMatcher.match(uri))
            ?: throw FileNotFoundException("Shared asset not available: $uri")
        return when (asset) {
            is ResolvedSharedAsset.LocalFile -> AssetFileDescriptor(
                ParcelFileDescriptor.open(asset.file, ParcelFileDescriptor.MODE_READ_ONLY),
                0L,
                asset.file.length(),
            )
            is ResolvedSharedAsset.ExternalUri -> {
                val ctx = context ?: throw FileNotFoundException("Provider has no context")
                ctx.contentResolver.openAssetFileDescriptor(asset.uri.toUri(), "r")
                    ?: throw FileNotFoundException("External audio asset descriptor unavailable: $uri")
            }
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("HoshiSharedDataProvider is read-only")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("HoshiSharedDataProvider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("HoshiSharedDataProvider is read-only")

    private fun resolveAsset(match: Int): ResolvedSharedAsset? = when (match) {
        CODE_AUDIO -> resolver.resolveAudio()
        CODE_PACK -> resolver.resolveEnrichmentPack()
        CODE_ACCENT -> resolver.resolveSentencePart(SentenceModelPart.Accent)
        CODE_DICTIONARY -> resolver.resolveSentencePart(SentenceModelPart.Dictionary)
        else -> null
    }

    private fun requireReadOnlyMode(mode: String) {
        if (mode != "r") {
            throw SecurityException("HoshiSharedDataProvider is read-only (requested mode: $mode)")
        }
    }

    private companion object {
        const val CODE_STATUS = 1
        const val CODE_AUDIO = 2
        const val CODE_PACK = 3
        const val CODE_ACCENT = 4
        const val CODE_DICTIONARY = 5

        val DEFAULT_OPENABLE_COLUMNS = arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
        )
    }
}
