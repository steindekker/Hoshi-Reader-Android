package moe.antimony.hoshi.features.setup

import com.sun.net.httpserver.HttpServer
import hoshi.card.setup.HoshiCardInstallStep
import hoshi.card.setup.InstalledAudioIdentity
import hoshi.card.setup.SetupAsset
import hoshi.card.setup.SetupAudioServer
import hoshi.card.setup.SetupAudioUpdateStatus
import hoshi.card.setup.SetupFailure
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import moe.antimony.hoshi.features.anki.AnkiFieldTemplates
import moe.antimony.hoshi.features.anki.AnkiSettings
import moe.antimony.hoshi.features.anki.defaultAnkiCardFormat
import moe.antimony.hoshi.features.audio.AudioSettings
import moe.antimony.hoshi.features.audio.AudioSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupDownloadTest {
    @Test
    fun damagedDownloadDoesNotMarkSetupComplete() {
        val harness = harness(corrupt = "sankoku8.zip")
        try {
            val error = runCatching { harness.download.run {} }.exceptionOrNull()
            assertTrue(error is SetupFailure)
            assertEquals(SetupFailure.Reason.Damaged, (error as SetupFailure).reason)
            assertFalse(harness.completed)
            assertFalse(harness.ankiApplied)
        } finally {
            harness.close()
        }
    }

    @Test
    fun setupInstallsPackAndAudioServerButNeverTheOfflineAudio() {
        val harness = harness()
        try {
            harness.download.run {}
            assertFalse(harness.requests.contains("android.db"))
            assertFalse(harness.audioEnabled)
            assertTrue(harness.completed)
            assertTrue(harness.ankiApplied)
            assertEquals(listOf("sankoku8.zip"), harness.imported)
            assertEquals(listOf("${harness.baseUrl}/setup.json"), harness.cardDataCatalogs)
            assertEquals(SetupAudioServer("Box", "https://audio.example/?term={term}&reading={reading}"), harness.audioServer)
        } finally {
            harness.close()
        }
    }

    @Test
    fun alreadyInstalledDictionaryIsNotDownloadedAgain() {
        val harness = harness(installedTitles = setOf("三省堂国語辞典　第八版"))
        try {
            harness.download.run {}
            assertFalse(harness.requests.contains("sankoku8.zip"))
            assertTrue(harness.imported.isEmpty())
            assertTrue(harness.completed)
        } finally {
            harness.close()
        }
    }

    @Test
    fun failedPackInstallDoesNotMarkSetupComplete() {
        val harness = harness(packFails = true)
        try {
            val error = runCatching { harness.download.run {} }.exceptionOrNull()
            assertTrue(error is SetupFailure)
            assertFalse(harness.completed)
        } finally {
            harness.close()
        }
    }

    @Test
    fun backgroundAudioDownloadInstallsAndEnablesTheDatabase() {
        val harness = harness()
        try {
            harness.download.downloadAudio {}
            assertTrue(harness.requests.contains("android.db"))
            assertArrayEquals("audio".toByteArray(), harness.installedAudio)
            assertEquals("audio-v2", harness.installedAudioAsset?.installVersion)
            assertTrue(harness.audioEnabled)
        } finally {
            harness.close()
        }
    }

    @Test
    fun checkAudioUpdateDetectsUpToDateNewerAndLegacyUnknownVersion() {
        val fresh = harness(installedAudioIdentity = null)
        try {
            assertTrue(fresh.download.checkAudioUpdate() is SetupAudioUpdateStatus.NotInstalled)
        } finally {
            fresh.close()
        }

        val audioSha = sha256("audio".toByteArray())
        val upToDate = harness(
            installedAudioIdentity = InstalledAudioIdentity(
                version = "audio-v2",
                sha256 = audioSha,
                sizeBytes = 5L,
            ),
        )
        try {
            assertTrue(upToDate.download.checkAudioUpdate() is SetupAudioUpdateStatus.UpToDate)
        } finally {
            upToDate.close()
        }

        val outdated = harness(
            installedAudioIdentity = InstalledAudioIdentity(
                version = "audio-v1",
                sha256 = "0000",
                sizeBytes = 5L,
            ),
        )
        try {
            val status = outdated.download.checkAudioUpdate()
            assertTrue(status is SetupAudioUpdateStatus.UpdateAvailable)
            assertFalse((status as SetupAudioUpdateStatus.UpdateAvailable).installedVersionUnknown)
        } finally {
            outdated.close()
        }

        val legacy = harness(
            installedAudioIdentity = InstalledAudioIdentity(
                version = null,
                sha256 = null,
                sizeBytes = 999L,
            ),
        )
        try {
            val status = legacy.download.checkAudioUpdate()
            assertTrue(status is SetupAudioUpdateStatus.UpdateAvailable)
            assertTrue((status as SetupAudioUpdateStatus.UpdateAvailable).installedVersionUnknown)
        } finally {
            legacy.close()
        }
    }

    @Test
    fun installOrUpdateAudioReplacesOnSuccessAndPreservesExistingOnDamagedDownload() {
        val damaged = harness(
            corrupt = "android.db",
            installedAudioIdentity = InstalledAudioIdentity(version = "audio-v1", sha256 = "old", sizeBytes = 99L),
        )
        try {
            val error = runCatching { damaged.download.installOrUpdateAudio {} }.exceptionOrNull()
            assertTrue(error is SetupFailure)
            assertEquals(SetupFailure.Reason.Damaged, (error as SetupFailure).reason)
            assertEquals(null, damaged.installedAudio)
            assertFalse(damaged.audioEnabled)
        } finally {
            damaged.close()
        }

        val valid = harness(
            installedAudioIdentity = InstalledAudioIdentity(version = "audio-v1", sha256 = "old", sizeBytes = 99L),
        )
        try {
            val status = valid.download.installOrUpdateAudio {}
            assertTrue(status is SetupAudioUpdateStatus.UpToDate)
            assertArrayEquals("audio".toByteArray(), valid.installedAudio)
            assertEquals("audio-v2", valid.installedAudioAsset?.installVersion)
            assertTrue(valid.audioEnabled)
        } finally {
            valid.close()
        }
    }

    @Test
    fun reorderPutsJitsuyoThenSankokuThenJmdictFirst() {
        val moves = mutableListOf<Pair<Int, Int>>()
        reorderTermDictionaries(listOf("JMdict", "三省堂", "実用", "Other")) { from, to ->
            moves += from to to
        }
        assertEquals(listOf(2 to 0, 2 to 1), moves)
    }

    @Test
    fun fallbackAudioServerGoesRightAfterTheOfflineDatabase() {
        val server = SetupAudioServer("Box", "https://audio.example/?term={term}&reading={reading}")
        val withLocal = AudioSettings().withLocalAudioEnabled(true).withFallbackAudioServer(server)
        assertEquals(AudioSettings.LocalAudioSource, withLocal.audioSources[0])
        assertEquals(AudioSource("Box", server.url), withLocal.audioSources[1])
        assertEquals(AudioSettings.DefaultAudioSources, withLocal.audioSources.drop(2))

        val withoutLocal = AudioSettings().withFallbackAudioServer(server)
        assertEquals(AudioSource("Box", server.url), withoutLocal.audioSources.first())
        assertEquals(withoutLocal, withoutLocal.withFallbackAudioServer(server))
    }

    @Test
    fun seamlessFormatIsWrittenOnlyWhenEveryFormatIsUnmapped() {
        val empty = AnkiSettings(
            cardFormats = listOf(
                defaultAnkiCardFormat("first").copy(tags = "old"),
                defaultAnkiCardFormat("second"),
            ),
        )
        val written = empty.withSeamlessFormatIfUnmapped()
        assertEquals(listOf("first"), written.cardFormats.map { it.id })
        val format = written.cardFormats.single()
        assertEquals(AnkiFieldTemplates.HoshiNoteType, format.selectedNoteTypeName)
        assertEquals(AnkiFieldTemplates.HoshiDeckName, format.selectedDeckName)
        assertEquals("{definition}", format.fieldMappings["Meaning"])
        assertEquals("{sentence-pitch}", format.fieldMappings["Sentence"])
        assertEquals("hoshi", format.tags)

        val mapped = defaultAnkiCardFormat("kept").copy(fieldMappings = mapOf("Term" to "{expression}"), tags = "keep")
        val custom = AnkiSettings(cardFormats = listOf(defaultAnkiCardFormat("empty"), mapped))
        assertSame(custom, custom.withSeamlessFormatIfUnmapped())
    }

    private fun harness(
        corrupt: String? = null,
        installedTitles: Set<String> = emptySet(),
        packFails: Boolean = false,
        installedAudioIdentity: InstalledAudioIdentity? = null,
    ): Harness {
        val dictionary = "sankoku".toByteArray()
        val accent = "accent".toByteArray()
        val sentenceDictionary = "sudachi".toByteArray()
        val audio = "audio".toByteArray()
        val files = mapOf(
            "sankoku8.zip" to dictionary,
            "jrp-accent.sqlite" to accent,
            "sudachi-system.dic" to sentenceDictionary,
            "android.db" to audio,
        )
        val manifest = """
            {"format":1,"extra":1,"dictionaries":[${asset("sankoku8.zip", dictionary, "sankoku8", title = "三省堂国語辞典　第八版")}],
            "sentence":{"format":1,"accent":${asset("jrp-accent.sqlite", accent, version = "acc-1")},
            "dictionary":${asset("sudachi-system.dic", sentenceDictionary, version = "dic-1")}},
            "audio":${asset("android.db", audio, version = "audio-v2")},
            "pack":"pack.json",
            "audioServer":{"name":"Box","url":"https://audio.example/?term={term}&reading={reading}"}}
        """.trimIndent()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = mutableListOf<String>()
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path.removePrefix("/")
            if (path == "setup.json") {
                val body = manifest.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
                return@createContext
            }
            requests += path
            val bytes = files.getValue(path)
            val body = if (path == corrupt) ByteArray(bytes.size) { 1 } else bytes
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val workDir = Files.createTempDirectory("setup-work").toFile()
        val installedAudio = mutableListOf<ByteArray>()
        var installedAudioAsset: SetupAsset? = null
        var audioEnabled = false
        var ankiApplied = false
        var completed = false
        val imported = mutableListOf<String>()
        val cardDataCatalogs = mutableListOf<String>()
        var audioServer: SetupAudioServer? = null
        val download = SetupDownload(
            workDir = workDir,
            openConnection = { it.openConnection() as HttpURLConnection },
            importZip = { file, _ ->
                imported += file.name
                1
            },
            lowRam = { false },
            termTitles = { emptyList() },
            installedTitles = { installedTitles },
            moveTerm = { _, _ -> },
            installCardData = { catalogUrl, manifest, onProgress ->
                cardDataCatalogs += catalogUrl
                check(manifest.pack == "pack.json")
                onProgress(HoshiCardInstallStep.Pack, 100)
                if (packFails) throw SetupFailure(SetupFailure.Reason.Damaged)
            },
            addAudioServer = { audioServer = it },
            installedAudio = { installedAudioIdentity },
            installAudio = { file, asset ->
                installedAudio += file.readBytes()
                installedAudioAsset = asset
            },
            enableAudio = { audioEnabled = true },
            applyAnki = { ankiApplied = true },
            markComplete = { completed = true },
            catalogUrl = "http://127.0.0.1:${server.address.port}/setup.json",
        )
        return Harness(
            server = server,
            baseUrl = "http://127.0.0.1:${server.address.port}",
            cardDataCatalogs = cardDataCatalogs,
            audioServerBox = { audioServer },
            download = download,
            requests = requests,
            imported = imported,
            installedAudioBox = installedAudio,
            installedAudioAssetBox = { installedAudioAsset },
            audioEnabledBox = { audioEnabled },
            ankiAppliedBox = { ankiApplied },
            completedBox = { completed },
            directories = listOf(workDir),
        )
    }

    private class Harness(
        private val server: HttpServer,
        val baseUrl: String,
        val cardDataCatalogs: List<String>,
        private val audioServerBox: () -> SetupAudioServer?,
        val download: SetupDownload,
        val requests: List<String>,
        val imported: List<String>,
        private val installedAudioBox: List<ByteArray>,
        private val installedAudioAssetBox: () -> SetupAsset?,
        private val audioEnabledBox: () -> Boolean,
        private val ankiAppliedBox: () -> Boolean,
        private val completedBox: () -> Boolean,
        private val directories: List<File>,
    ) : AutoCloseable {
        val installedAudio: ByteArray? get() = installedAudioBox.singleOrNull()
        val installedAudioAsset: SetupAsset? get() = installedAudioAssetBox()
        val audioServer: SetupAudioServer? get() = audioServerBox()
        val audioEnabled: Boolean get() = audioEnabledBox()
        val ankiApplied: Boolean get() = ankiAppliedBox()
        val completed: Boolean get() = completedBox()

        override fun close() {
            server.stop(0)
            directories.forEach { it.deleteRecursively() }
        }
    }
}

private fun asset(file: String, bytes: ByteArray, id: String = "", version: String = "", title: String = ""): String {
    val idPart = if (id.isEmpty()) "" else """"id":"$id","""
    val versionPart = if (version.isEmpty()) "" else """"version":"$version","""
    val titlePart = if (title.isEmpty()) "" else """"title":"$title","""
    return """{$idPart$versionPart$titlePart"file":"$file","size":${bytes.size},"sha256":"${sha256(bytes)}"}"""
}

private fun sha256(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}
