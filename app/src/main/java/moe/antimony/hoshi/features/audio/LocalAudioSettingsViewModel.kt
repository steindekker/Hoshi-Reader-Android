package moe.antimony.hoshi.features.audio

import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import hoshi.card.setup.SetupAsset
import hoshi.card.setup.SetupAudioUpdateStatus
import hoshi.card.setup.SetupFailure
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.settings.SettingsLoadState
import moe.antimony.hoshi.features.setup.SetupRepository
import moe.antimony.hoshi.importing.UnsupportedImportFileTypeException
import moe.antimony.hoshi.ui.UiText
import moe.antimony.hoshi.ui.withErrorDetails

internal sealed interface LocalAudioCatalogUpdateState {
    data object Idle : LocalAudioCatalogUpdateState
    data object Checking : LocalAudioCatalogUpdateState
    data object NotInCatalog : LocalAudioCatalogUpdateState
    data class UpToDate(val asset: SetupAsset) : LocalAudioCatalogUpdateState
    data class UpdateAvailable(
        val asset: SetupAsset,
        val isFirstInstall: Boolean,
        val installedVersionUnknown: Boolean,
    ) : LocalAudioCatalogUpdateState
    data class Downloading(val percent: Int, val installing: Boolean = false) : LocalAudioCatalogUpdateState
    data object Updated : LocalAudioCatalogUpdateState
    data class Failed(val message: UiText) : LocalAudioCatalogUpdateState

    val isBusy: Boolean
        get() = this is Checking || this is Downloading
}

internal data class LocalAudioSettingsState(
    val database: SettingsLoadState<LocalAudioDatabaseInfo?> = SettingsLoadState.Loading,
    val source: LocalAudioSourceUiState = LocalAudioSourceUiState(),
    val hasRetainedPrivateDatabase: Boolean = false,
    val isRefreshing: Boolean = false,
    val isMutating: Boolean = false,
    val importMode: LocalAudioImportMode? = null,
    val copyProgress: LocalAudioImportProgress? = null,
    val readError: UiText? = null,
    val operationError: UiText? = null,
    val catalogConfigured: Boolean = false,
    val catalogUpdate: LocalAudioCatalogUpdateState = LocalAudioCatalogUpdateState.Idle,
) {
    val isBusy: Boolean get() = isRefreshing || isMutating || catalogUpdate.isBusy
    val databaseInfo: LocalAudioDatabaseInfo?
        get() = (database as? SettingsLoadState.Loaded)?.value
}

@HiltViewModel
internal class LocalAudioSettingsViewModel internal constructor(
    private val actions: LocalAudioSettingsActions,
) : ViewModel() {
    @Inject constructor(
        repository: LocalAudioRepository,
        setupRepository: SetupRepository,
    ) : this(RepositorySettingsActions(repository, setupRepository))

    private val mutableState = MutableStateFlow(
        LocalAudioSettingsState(catalogConfigured = actions.isCatalogConfigured),
    )
    val state = mutableState.asStateFlow()
    private var refreshJob: Job? = null

    init {
        refresh()
    }

    fun refresh() {
        if (state.value.isBusy) return
        mutableState.update { it.copy(isRefreshing = true) }
        refreshJob = viewModelScope.launch {
            try {
                loadDatabase()
            } finally {
                mutableState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun importDatabase(uri: Uri, mode: LocalAudioImportMode) {
        val error = if (mode == LocalAudioImportMode.Copy) R.string.audio_import_android_db_failed else R.string.audio_link_database_failed
        mutate(error, importMode = mode) {
            var lastProgressUpdate = 0L
            val database = actions.importDatabase(uri, mode) { progress ->
                if (mode == LocalAudioImportMode.Copy &&
                    (progress.totalBytes == progress.copiedBytes ||
                        progress.copiedBytes - lastProgressUpdate >= ProgressUpdateBytes)
                ) {
                    lastProgressUpdate = progress.copiedBytes
                    mutableState.update { it.copy(copyProgress = progress) }
                }
            }
            loadDetails(database)
        }
    }

    fun deleteDatabase() {
        val database = state.value.databaseInfo ?: return
        if (state.value.isBusy) return
        val error = if (database.isExternal) R.string.audio_unlink_database_failed else R.string.audio_delete_database_failed
        mutate(error) {
            val result = runCatching { actions.deleteDatabase() }
            (result.exceptionOrNull() as? CancellationException)?.let { throw it }
            // A failed private file deletion can leave an unbound copy available for cleanup.
            loadDatabase()
            result.getOrThrow()
        }
    }

    fun deleteRetainedPrivateDatabase() {
        if (state.value.isBusy || !state.value.hasRetainedPrivateDatabase) return
        mutate(R.string.audio_delete_database_failed) {
            try {
                actions.deleteRetainedPrivateDatabase()
                mutableState.update { it.copy(hasRetainedPrivateDatabase = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                loadDatabase()
                throw error
            }
        }
    }

    fun setSourceOrder(generation: String, expectedOrder: List<String>, sourceOrder: List<String>) {
        val current = state.value
        val config = current.source.config ?: return
        if (current.databaseInfo?.generation != generation || config.sourceOrder != expectedOrder) return
        saveSources(optimisticSource = config.copy(sourceOrder = sourceOrder)) {
            actions.updateSourceOrder(generation, expectedOrder, sourceOrder)
        }
    }

    fun setSourceEnabled(source: String, enabled: Boolean) {
        if (state.value.source.config?.sourceOrder?.contains(source) != true) return
        saveSources { actions.updateSourceEnabled(source, enabled) }
    }

    fun checkForCatalogUpdate() {
        if (!actions.isCatalogConfigured || state.value.isBusy) return
        mutableState.update {
            it.copy(
                catalogUpdate = LocalAudioCatalogUpdateState.Checking,
                operationError = null,
            )
        }
        viewModelScope.launch {
            try {
                refreshJob?.join()
                val next = when (val status = actions.checkCatalogAudioUpdate()) {
                    SetupAudioUpdateStatus.NotInCatalog -> LocalAudioCatalogUpdateState.NotInCatalog
                    is SetupAudioUpdateStatus.UpToDate -> LocalAudioCatalogUpdateState.UpToDate(status.asset)
                    is SetupAudioUpdateStatus.NotInstalled -> LocalAudioCatalogUpdateState.UpdateAvailable(
                        asset = status.asset,
                        isFirstInstall = true,
                        installedVersionUnknown = false,
                    )
                    is SetupAudioUpdateStatus.UpdateAvailable -> LocalAudioCatalogUpdateState.UpdateAvailable(
                        asset = status.asset,
                        isFirstInstall = false,
                        installedVersionUnknown = status.installedVersionUnknown,
                    )
                }
                mutableState.update { it.copy(catalogUpdate = next) }
            } catch (cancelled: CancellationException) {
                mutableState.update { it.copy(catalogUpdate = LocalAudioCatalogUpdateState.Idle) }
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(catalogUpdate = LocalAudioCatalogUpdateState.Failed(catalogErrorText(error))) }
            }
        }
    }

    fun downloadCatalogUpdate() {
        if (!actions.isCatalogConfigured || state.value.isBusy) return
        val asset = (state.value.catalogUpdate as? LocalAudioCatalogUpdateState.UpdateAvailable)?.asset
        mutableState.update {
            it.copy(
                catalogUpdate = LocalAudioCatalogUpdateState.Downloading(percent = 0, installing = false),
                operationError = null,
            )
        }
        viewModelScope.launch {
            try {
                refreshJob?.join()
                var lastPercent = -1
                var lastInstalling = false
                val status = actions.installCatalogAudio(asset) { percent, installing ->
                    if (percent != lastPercent || installing != lastInstalling) {
                        lastPercent = percent
                        lastInstalling = installing
                        mutableState.update {
                            it.copy(
                                catalogUpdate = LocalAudioCatalogUpdateState.Downloading(
                                    percent = percent.coerceIn(0, 100),
                                    installing = installing,
                                ),
                            )
                        }
                    }
                }
                if (status is SetupAudioUpdateStatus.NotInCatalog) {
                    mutableState.update { it.copy(catalogUpdate = LocalAudioCatalogUpdateState.NotInCatalog) }
                } else {
                    loadDatabase()
                    mutableState.update { it.copy(catalogUpdate = LocalAudioCatalogUpdateState.Updated) }
                }
            } catch (cancelled: CancellationException) {
                mutableState.update { it.copy(catalogUpdate = LocalAudioCatalogUpdateState.Idle) }
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(catalogUpdate = LocalAudioCatalogUpdateState.Failed(catalogErrorText(error))) }
            }
        }
    }

    private fun catalogErrorText(error: Exception): UiText = when ((error as? SetupFailure)?.reason) {
        SetupFailure.Reason.Unreachable -> UiText.Resource(R.string.audio_catalog_error_unreachable)
        SetupFailure.Reason.Damaged -> UiText.Resource(R.string.audio_catalog_error_damaged)
        SetupFailure.Reason.Format -> UiText.Resource(R.string.audio_catalog_error_format)
        null -> UiText.Resource(R.string.audio_catalog_error_generic).withErrorDetails(error)
    }

    private fun saveSources(
        optimisticSource: LocalAudioSourceConfig? = null,
        save: suspend () -> LocalAudioSourceConfig?,
    ) {
        val current = state.value
        if (current.isBusy) return
        mutate(R.string.audio_local_source_save_failed, optimisticSource = optimisticSource) {
            val result = runCatching { save() }
            (result.exceptionOrNull() as? CancellationException)?.let { cancelled ->
                mutableState.update { it.copy(source = current.source) }
                throw cancelled
            }
            if (result.isSuccess && result.getOrNull() == null) {
                loadDatabase()
            } else {
                mutableState.update { it.copy(source = current.source.withSaveResult(result.map { checkNotNull(it) })) }
            }
        }
    }

    private suspend fun loadDatabase() {
        val database = try {
            actions.databaseInfo()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = UiText.Resource(R.string.audio_local_database_read_failed).withErrorDetails(error)
            mutableState.update {
                if (it.database is SettingsLoadState.Loaded) {
                    it.copy(source = LocalAudioSourceUiState(), readError = message)
                } else {
                    it.copy(database = SettingsLoadState.Failed(message))
                }
            }
            return
        }
        loadDetails(database)
    }

    private suspend fun loadDetails(database: LocalAudioDatabaseInfo?) {
        mutableState.update {
            it.copy(
                database = SettingsLoadState.Loaded(database),
                source = if (it.databaseInfo == database) it.source else LocalAudioSourceUiState(),
                readError = null,
            )
        }
        try {
            val retained = actions.hasRetainedPrivateDatabase()
            mutableState.update { it.copy(hasRetainedPrivateDatabase = retained) }
            val config = database?.let { actions.ensureSourceConfig() }
            mutableState.update { it.copy(source = it.source.copy(config = config)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = UiText.Resource(R.string.audio_local_database_read_failed).withErrorDetails(error)
            mutableState.update { it.copy(source = LocalAudioSourceUiState(), readError = message) }
        }
    }

    private fun mutate(
        @StringRes errorResource: Int,
        importMode: LocalAudioImportMode? = null,
        optimisticSource: LocalAudioSourceConfig? = null,
        block: suspend () -> Unit,
    ) {
        if (state.value.isMutating) return
        mutableState.update {
            it.copy(
                source = optimisticSource?.let { config -> it.source.copy(config = config) } ?: it.source,
                isMutating = true,
                operationError = null,
                importMode = importMode,
                copyProgress = if (importMode == LocalAudioImportMode.Copy) LocalAudioImportProgress(0, null) else null,
            )
        }
        viewModelScope.launch {
            try {
                // A picker result can arrive during the initial load or resume refresh.
                refreshJob?.join()
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val resource = (error as? UnsupportedImportFileTypeException)?.messageRes ?: errorResource
                val message = UiText.Resource(resource).withErrorDetails(error)
                mutableState.update { it.copy(operationError = message) }
            } finally {
                mutableState.update { it.copy(isMutating = false, importMode = null, copyProgress = null) }
            }
        }
    }
}

internal interface LocalAudioSettingsActions {
    val isCatalogConfigured: Boolean get() = false
    suspend fun databaseInfo(): LocalAudioDatabaseInfo?
    suspend fun ensureSourceConfig(): LocalAudioSourceConfig
    suspend fun importDatabase(
        uri: Uri,
        mode: LocalAudioImportMode,
        onProgress: (LocalAudioImportProgress) -> Unit,
    ): LocalAudioDatabaseInfo
    suspend fun deleteDatabase()
    suspend fun updateSourceOrder(generation: String, expectedOrder: List<String>, sourceOrder: List<String>): LocalAudioSourceConfig?
    suspend fun updateSourceEnabled(source: String, enabled: Boolean): LocalAudioSourceConfig
    suspend fun hasRetainedPrivateDatabase(): Boolean
    suspend fun deleteRetainedPrivateDatabase()
    suspend fun checkCatalogAudioUpdate(): SetupAudioUpdateStatus = SetupAudioUpdateStatus.NotInCatalog
    suspend fun installCatalogAudio(
        asset: SetupAsset?,
        onProgress: (percent: Int, installing: Boolean) -> Unit,
    ): SetupAudioUpdateStatus = SetupAudioUpdateStatus.NotInCatalog
}

private class RepositorySettingsActions(
    private val repository: LocalAudioRepository,
    private val setupRepository: SetupRepository,
) : LocalAudioSettingsActions {
    override val isCatalogConfigured: Boolean get() = setupRepository.isCatalogConfigured
    override suspend fun databaseInfo() = repository.databaseInfo()
    override suspend fun ensureSourceConfig() = repository.ensureSourceConfig()
    override suspend fun importDatabase(
        uri: Uri,
        mode: LocalAudioImportMode,
        onProgress: (LocalAudioImportProgress) -> Unit,
    ) = repository.importDatabase(uri, mode, onProgress)
    override suspend fun deleteDatabase() = repository.deleteDatabase()
    override suspend fun updateSourceOrder(generation: String, expectedOrder: List<String>, sourceOrder: List<String>) =
        repository.updateSourceOrder(generation, expectedOrder, sourceOrder)
    override suspend fun updateSourceEnabled(source: String, enabled: Boolean) = repository.updateSourceEnabled(source, enabled)
    override suspend fun hasRetainedPrivateDatabase() = repository.hasRetainedPrivateDatabase()
    override suspend fun deleteRetainedPrivateDatabase() = repository.deleteRetainedPrivateDatabase()
    override suspend fun checkCatalogAudioUpdate(): SetupAudioUpdateStatus = setupRepository.checkAudioUpdate()
    override suspend fun installCatalogAudio(
        asset: SetupAsset?,
        onProgress: (percent: Int, installing: Boolean) -> Unit,
    ): SetupAudioUpdateStatus = setupRepository.installOrUpdateAudio(asset) { progress ->
        onProgress(progress.percent ?: if (progress.importing) 100 else 0, progress.importing)
    }
}

private const val ProgressUpdateBytes = 64L * 1024L * 1024L
