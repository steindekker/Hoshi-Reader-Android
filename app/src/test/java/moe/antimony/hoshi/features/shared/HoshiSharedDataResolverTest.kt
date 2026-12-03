package moe.antimony.hoshi.features.shared

import hoshi.card.jrp.SentenceModelPart
import hoshi.card.pack.EnrichmentPackFormat
import hoshi.card.shared.HoshiSharedData
import java.io.File
import java.nio.file.Files
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.LocalAudioBinding
import moe.antimony.hoshi.features.audio.LocalAudioBindingStore
import moe.antimony.hoshi.features.audio.LocalAudioStoredState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HoshiSharedDataResolverTest {
    private lateinit var filesDir: File
    private lateinit var resolver: HoshiSharedDataResolver

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("hoshi-shared-resolver").toFile()
        resolver = HoshiSharedDataResolver(filesDir)
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    @Test
    fun reportsAllAssetsUnavailableWhenEmpty() {
        assertNull(resolver.resolveAudio())
        assertNull(resolver.resolveEnrichmentPack())
        assertNull(resolver.resolveSentencePart(SentenceModelPart.Accent))
        assertNull(resolver.resolveSentencePart(SentenceModelPart.Dictionary))

        val rows = resolver.statusRows()
        assertEquals(4, rows.size)
        assertTrue(rows.none { it.available })
    }

    @Test
    fun resolvesPrivateBoundAudioDatabase() {
        val audioDir = File(filesDir, "Audio").apply { mkdirs() }
        val dbFile = File(audioDir, "android-12345678-1234-1234-1234-123456789abc.db").apply {
            writeBytes(ByteArray(128) { 1 })
        }
        LocalAudioBindingStore(filesDir.resolve("local-audio")).write(
            LocalAudioStoredState(
                active = LocalAudioBinding(
                    generation = "gen-1",
                    displayName = "android.db",
                    sizeBytes = dbFile.length(),
                    privateFileName = dbFile.name,
                ),
            ),
        )

        val resolved = resolver.resolveAudio() as ResolvedSharedAsset.LocalFile
        assertEquals(dbFile, resolved.file)
        assertEquals("gen-1", resolved.version)
        assertEquals(128L, resolved.sizeBytes)
        assertEquals(HoshiSharedData.MimeSqlite, resolved.mimeType)
    }

    @Test
    fun resolvesExternalSafAudioDatabase() {
        LocalAudioBindingStore(filesDir.resolve("local-audio")).write(
            LocalAudioStoredState(
                active = LocalAudioBinding(
                    generation = "gen-saf",
                    displayName = "custom.db",
                    sizeBytes = 4096L,
                    uri = "content://com.android.externalstorage.documents/document/primary%3Aandroid.db",
                ),
            ),
        )

        val resolved = resolver.resolveAudio() as ResolvedSharedAsset.ExternalUri
        assertEquals("content://com.android.externalstorage.documents/document/primary%3Aandroid.db", resolved.uri)
        assertEquals("gen-saf", resolved.version)
        assertEquals(4096L, resolved.sizeBytes)
    }

    @Test
    fun resolvesLegacyAudioFileWithoutBindingStore() {
        val legacy = filesDir.resolve(AudioSettings.LocalAudioPath)
        legacy.parentFile?.mkdirs()
        legacy.writeBytes(ByteArray(64) { 2 })

        val resolved = resolver.resolveAudio() as ResolvedSharedAsset.LocalFile
        assertEquals(legacy, resolved.file)
        assertEquals(64L, resolved.sizeBytes)
    }

    @Test
    fun resolvesEnrichmentPackAndVersionedSentenceModel() {
        val enrichDir = File(filesDir, EnrichmentPackFormat.DIRECTORY).apply { mkdirs() }
        val packFile = File(enrichDir, EnrichmentPackFormat.FILE_NAME).apply { writeBytes(ByteArray(256) { 3 }) }
        val accentFile = File(enrichDir, SentenceModelPart.Accent.fileName).apply { writeBytes(ByteArray(512) { 4 }) }
        val dictFile = File(enrichDir, SentenceModelPart.Dictionary.fileName).apply { writeBytes(ByteArray(1024) { 5 }) }

        // Without .version sidecars, sentence model parts count as not installed (matching JrpSentenceModel).
        assertNull(resolver.resolveSentencePart(SentenceModelPart.Accent))
        assertNull(resolver.resolveSentencePart(SentenceModelPart.Dictionary))

        File(enrichDir, SentenceModelPart.Accent.fileName + ".version").writeText("accent-v1\n")
        File(enrichDir, SentenceModelPart.Dictionary.fileName + ".version").writeText("dict-v2\n")

        val pack = resolver.resolveEnrichmentPack()!!
        assertEquals(packFile, pack.file)
        assertEquals(256L, pack.sizeBytes)

        val accent = resolver.resolveSentencePart(SentenceModelPart.Accent)!!
        assertEquals(accentFile, accent.file)
        assertEquals("accent-v1", accent.version)
        assertEquals(HoshiSharedData.MimeSqlite, accent.mimeType)

        val dict = resolver.resolveSentencePart(SentenceModelPart.Dictionary)!!
        assertEquals(dictFile, dict.file)
        assertEquals("dict-v2", dict.version)
        assertEquals(HoshiSharedData.MimeBinary, dict.mimeType)

        val rowsByAsset = resolver.statusRows().associateBy { it.assetId }
        assertFalse(rowsByAsset.getValue(HoshiSharedData.AssetAudio).available)
        assertTrue(rowsByAsset.getValue(HoshiSharedData.AssetPack).available)
        assertTrue(rowsByAsset.getValue(HoshiSharedData.AssetSentenceAccent).available)
        assertTrue(rowsByAsset.getValue(HoshiSharedData.AssetSentenceDictionary).available)
    }
}
