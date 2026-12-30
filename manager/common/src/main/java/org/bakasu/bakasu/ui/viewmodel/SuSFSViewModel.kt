package org.bakasu.bakasu.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bakasu.bakasu.domain.model.OpenRedirectItem
import org.bakasu.bakasu.domain.model.SuSFSConfig
import org.bakasu.bakasu.domain.model.SuSFSSlotInfo
import org.bakasu.bakasu.domain.model.SuSFSStatusInfo
import org.bakasu.bakasu.domain.model.SuSFSUidFilterApp
import org.bakasu.bakasu.domain.model.SusKstatItem
import org.bakasu.bakasu.domain.model.SusKstatStatically
import org.bakasu.bakasu.domain.model.SusKstatType
import org.bakasu.bakasu.domain.model.SusPathItem
import org.bakasu.bakasu.domain.model.UidScheme
import org.bakasu.bakasu.domain.model.UnameConfig
import org.bakasu.bakasu.domain.usecase.SuSFSConfigUseCase

data class SuSFSUiState(
    val config: SuSFSConfig? = null,
    val uidFilterApps: List<SuSFSUidFilterApp> = emptyList(),
    val uidFilterAppsLoaded: Boolean = false,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val statusInfo: SuSFSStatusInfo? = null,
    val slotInfo: List<SuSFSSlotInfo>? = null,
    val importLeftOut: List<String> = emptyList(),
)

enum class SusKstatOperation {
    Normal,
    FullClone,
    Statically,
}

sealed interface SuSFSUiAction {
    data class Load(val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class Refresh(val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class SetEnabled(
        val enabled: Boolean,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class RestoreDefault(val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class LoadStatusInfo(
        val forceRefresh: Boolean = false,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class AddSusPath(
        val path: String,
        val loop: Boolean,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class RemoveSusPath(val path: String, val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class AddSusKstat(
        val path: String,
        val type: SusKstatOperation,
        val values: SusKstatStatically? = null,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class RemoveSusKstat(val path: String, val reply: SuSFSCommandReply? = null) : SuSFSUiAction

    data class SetUname(
        val release: String,
        val version: String,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class LoadSlotInfo(val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class EnableLog(val enabled: Boolean, val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class HideSusMnts(val enabled: Boolean, val reply: SuSFSCommandReply? = null) : SuSFSUiAction

    data class EnableAvcLogSpoofing(
        val enabled: Boolean,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class SetCmdlineOrBootconfig(
        val path: String,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class AddOpenRedirect(
        val targetPath: String,
        val redirectedPath: String,
        val uidScheme: UidScheme,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class RemoveOpenRedirect(
        val targetPath: String,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class AddSusMap(val path: String, val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class RemoveSusMap(val path: String, val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data object LoadUidFilterApps : SuSFSUiAction
    data class SetPriorityUidFilter(
        val packages: Set<String>,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class SetSusPathUidFilter(
        val packages: Set<String>,
        val reply: SuSFSCommandReply? = null,
    ) : SuSFSUiAction

    data class ExportConfig(val uri: String, val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data class ImportConfig(val uri: String, val reply: SuSFSCommandReply? = null) : SuSFSUiAction
    data object DismissImportLeftOut : SuSFSUiAction
}

sealed interface SuSFSCommandResult {
    data class BooleanValue(val value: Boolean) : SuSFSCommandResult
    data class ConfigValue(val value: SuSFSConfig) : SuSFSCommandResult
    data class StatusInfoValue(val value: SuSFSStatusInfo) : SuSFSCommandResult
    data class SlotInfoValue(val value: List<SuSFSSlotInfo>?) : SuSFSCommandResult
}

typealias SuSFSCommandReply = CompletableDeferred<SuSFSCommandResult>

sealed interface SuSFSUiEvent {
    data class Error(val message: String) : SuSFSUiEvent
}

/** Coordinates SUSFS operations while keeping the Compose layer independent of the repository. */
class SuSFSViewModel(
    private val configUseCase: SuSFSConfigUseCase,
) : ViewModel() {
    // an import goes on to its end when its page is left and this view model is cleared.
    // Not immediate: a reply is completed before the change is in the state, the import must not go on in between.
    val importScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** An import has ended after its page was left, or the config was replaced: what an open page shows is out of date. */
    val importsEnded: SharedFlow<Unit> = mutableImportsEnded.asSharedFlow()

    /** Adds all [items], returns how many were added. [pageScope] is the scope of the page that asks. */
    suspend fun <T> importAll(pageScope: CoroutineScope, items: List<T>, add: suspend (T) -> Boolean): Int {
        // a single add waits for no import, only for a restore asked for before it: that would delete it
        val isImport = items.size > 1
        replaceMutex.withLock { if (isImport) runningImports.update { it + 1 } }
        val added = try {
            items.count { add(it) }
        } finally {
            if (isImport) runningImports.update { it - 1 }
        }
        if (!pageScope.isActive) mutableImportsEnded.tryEmit(Unit)
        return added
    }

    private val mutableState = MutableStateFlow(SuSFSUiState())
    private val mutableEvents = MutableSharedFlow<SuSFSUiEvent>(extraBufferCapacity = 1)

    val state: StateFlow<SuSFSUiState> = mutableState.asStateFlow()
    val events: SharedFlow<SuSFSUiEvent> = mutableEvents.asSharedFlow()

    init {
        dispatch(SuSFSUiAction.Load())
    }

    fun dispatch(action: SuSFSUiAction) {
        when (action) {
            is SuSFSUiAction.Load -> runOperation(refresh = false, action.reply)

            is SuSFSUiAction.Refresh -> runOperation(refresh = true, action.reply)

            is SuSFSUiAction.SetEnabled -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.setConfigEnabled(action.enabled) }
                    ?.takeIf { it }
                    ?.let {
                        mutableState.value = mutableState.value.copy(
                            config = mutableState.value.config?.copy(enabled = action.enabled),
                        )
                    }
            }

            is SuSFSUiAction.RestoreDefault -> importScope.launch(Dispatchers.Main.immediate) {
                executeBoolean(action.reply) { replaceConfig { configUseCase.restoreDefaultConfig() } }
                    .ifSaved { null }
                mutableImportsEnded.tryEmit(Unit)
            }

            is SuSFSUiAction.LoadStatusInfo -> viewModelScope.launch {
                executeStatusInfo(action.reply, action.forceRefresh)
            }

            is SuSFSUiAction.AddSusPath -> importScope.launch(Dispatchers.Main.immediate) {
                executeBoolean(action.reply) {
                    if (action.loop) {
                        configUseCase.addSusPathLoop(action.path)
                    } else {
                        configUseCase.addSusPath(action.path)
                    }
                }.ifSaved { config ->
                    val others = config.sus_path.filterNot { it.path == action.path }
                    config.copy(sus_path = others.toSet() + SusPathItem(action.path, action.loop))
                }
            }

            is SuSFSUiAction.RemoveSusPath -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.removeSusPath(action.path) }
                    .ifSaved { config ->
                        config.copy(sus_path = config.sus_path.filterNot { it.path == action.path }.toSet())
                    }
            }

            is SuSFSUiAction.AddSusKstat -> importScope.launch(Dispatchers.Main.immediate) {
                val values = action.values ?: SusKstatStatically(
                    null, null, null, null, null, null,
                    null, null, null, null, null, null,
                )
                executeBoolean(action.reply) {
                    when (action.type) {
                        SusKstatOperation.Normal -> configUseCase.addSusKstat(action.path)
                        SusKstatOperation.FullClone -> configUseCase.addSusKstatFullClone(action.path)
                        SusKstatOperation.Statically -> configUseCase.addSusKstatStatically(action.path, values)
                    }
                }.ifSaved { config ->
                    val others = config.sus_kstat.filterNot { it.path == action.path }
                    val added = SusKstatItem(
                        path = action.path,
                        spoof_type = SusKstatType.valueOf(action.type.name),
                        statically = values.takeIf { action.type == SusKstatOperation.Statically },
                    )
                    config.copy(sus_kstat = others.toSet() + added)
                }
            }

            is SuSFSUiAction.RemoveSusKstat -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.removeSusKstat(action.path) }
                    .ifSaved { config ->
                        config.copy(sus_kstat = config.sus_kstat.filterNot { it.path == action.path }.toSet())
                    }
            }

            is SuSFSUiAction.SetUname -> viewModelScope.launch {
                executeBoolean(action.reply) {
                    configUseCase.setUname(
                        action.release,
                        action.version,
                    )
                }.ifSaved { it.copy(uname = UnameConfig(action.version, action.release)) }
            }

            is SuSFSUiAction.LoadSlotInfo -> viewModelScope.launch {
                executeSlotInfo(action.reply)
            }

            is SuSFSUiAction.EnableLog -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.enableLog(action.enabled) }
                    .ifSaved { it.copy(logging = action.enabled) }
            }

            is SuSFSUiAction.HideSusMnts -> viewModelScope.launch {
                executeBoolean(action.reply) {
                    configUseCase.hideSusMntsForNonSuProcs(action.enabled)
                }.ifSaved { it.copy(hide_sus_mnts_for_non_su_procs = action.enabled) }
            }

            is SuSFSUiAction.EnableAvcLogSpoofing -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.enableAvcLogSpoofing(action.enabled) }
                    .ifSaved { it.copy(avc_log_spoofing = action.enabled) }
            }

            is SuSFSUiAction.SetCmdlineOrBootconfig -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.setCmdlineOrBootconfig(action.path) }
                    .ifSaved { it.copy(cmdline_or_bootconfig = action.path) }
            }

            is SuSFSUiAction.AddOpenRedirect -> importScope.launch(Dispatchers.Main.immediate) {
                executeBoolean(action.reply) {
                    configUseCase.addOpenRedirect(
                        action.targetPath,
                        action.redirectedPath,
                        action.uidScheme,
                    )
                }.ifSaved { config ->
                    val others = config.open_redirect.filterNot { it.target_path == action.targetPath }
                    val added = OpenRedirectItem(action.targetPath, action.redirectedPath, action.uidScheme)
                    config.copy(open_redirect = others.toSet() + added)
                }
            }

            is SuSFSUiAction.RemoveOpenRedirect -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.removeOpenRedirect(action.targetPath) }
                    .ifSaved { config ->
                        val left = config.open_redirect.filterNot { it.target_path == action.targetPath }
                        config.copy(open_redirect = left.toSet())
                    }
            }

            is SuSFSUiAction.AddSusMap -> importScope.launch(Dispatchers.Main.immediate) {
                executeBoolean(action.reply) { configUseCase.addSusMap(action.path) }
                    .ifSaved { it.copy(sus_map = it.sus_map + action.path) }
            }

            is SuSFSUiAction.RemoveSusMap -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.removeSusMap(action.path) }
                    .ifSaved { it.copy(sus_map = it.sus_map - action.path) }
            }

            SuSFSUiAction.LoadUidFilterApps -> viewModelScope.launch {
                runCatching { configUseCase.loadUidFilterApps() }
                    .onSuccess { apps ->
                        mutableState.value = mutableState.value.copy(uidFilterApps = apps, uidFilterAppsLoaded = true)
                    }
                    .onFailure { mutableEvents.tryEmit(SuSFSUiEvent.Error(it.message.orEmpty())) }
            }

            is SuSFSUiAction.SetPriorityUidFilter -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.setPriorityUidFilter(action.packages) }
                    .ifSaved { it.copy(priority_uid_filter = action.packages) }
            }

            is SuSFSUiAction.SetSusPathUidFilter -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.setSusPathUidFilter(action.packages) }
                    .ifSaved { it.copy(sus_path_uid_filter = action.packages) }
            }

            is SuSFSUiAction.ExportConfig -> viewModelScope.launch {
                executeBoolean(action.reply) { configUseCase.exportConfig(action.uri) }
            }

            is SuSFSUiAction.ImportConfig -> importScope.launch(Dispatchers.Main.immediate) {
                executeBoolean(action.reply) {
                    val leftOut = replaceConfig { configUseCase.importConfig(action.uri) }
                    mutableState.value = mutableState.value.copy(importLeftOut = leftOut.orEmpty())
                    leftOut != null
                }.ifSaved { null }
                mutableImportsEnded.tryEmit(Unit)
            }

            SuSFSUiAction.DismissImportLeftOut ->
                mutableState.value = mutableState.value.copy(importLeftOut = emptyList())
        }
    }

    // for all view models: an import goes on in the one of a page that was left
    private companion object {
        val runningImports = MutableStateFlow(0)

        // held while the config is replaced: an import begins before or after it
        val replaceMutex = Mutex()
        val mutableImportsEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        // waits for the imports that run: their remaining entries would end up in the new config
        suspend fun <T> replaceConfig(replace: suspend () -> T): T = replaceMutex.withLock {
            runningImports.first { it == 0 }
            replace()
        }
    }

    private fun runOperation(refresh: Boolean, reply: SuSFSCommandReply?) {
        importScope.launch(Dispatchers.Main.immediate) {
            mutableState.value = mutableState.value.copy(
                isLoading = !refresh,
                isRefreshing = refresh,
            )
            runCatching {
                if (refresh) configUseCase.refreshConfig() else configUseCase.loadConfig()
            }.onSuccess { config ->
                mutableState.value = mutableState.value.copy(
                    config = config,
                    isLoading = false,
                    isRefreshing = false,
                )
                reply?.complete(SuSFSCommandResult.ConfigValue(config))
            }.onFailure {
                mutableState.value =
                    mutableState.value.copy(isLoading = false, isRefreshing = false)
                mutableEvents.tryEmit(SuSFSUiEvent.Error(it.message.orEmpty()))
                reply?.completeExceptionally(it)
            }
        }
    }

    private suspend fun executeBoolean(
        reply: SuSFSCommandReply?,
        operation: suspend () -> Boolean,
    ): Boolean? = runCatching { operation() }
        .onSuccess { value -> reply?.complete(SuSFSCommandResult.BooleanValue(value)) }
        .onFailure { error ->
            reply?.completeExceptionally(error)
            mutableEvents.tryEmit(SuSFSUiEvent.Error(error.message.orEmpty()))
        }
        .getOrNull()

    // the read after a change can fail: the replaced values must not stay in the state, the next change would save them again
    private fun Boolean?.ifSaved(change: (SuSFSConfig) -> SuSFSConfig?) {
        if (this == true) {
            mutableState.value = mutableState.value.copy(config = mutableState.value.config?.let(change))
        }
    }

    private suspend fun executeStatusInfo(reply: SuSFSCommandReply?, forceRefresh: Boolean) {
        runCatching { configUseCase.loadStatusInfo(forceRefresh) }
            .onSuccess { value ->
                mutableState.value = mutableState.value.copy(statusInfo = value)
                reply?.complete(SuSFSCommandResult.StatusInfoValue(value))
            }
            .onFailure { error ->
                reply?.completeExceptionally(error)
                mutableEvents.tryEmit(SuSFSUiEvent.Error(error.message.orEmpty()))
            }
    }

    private suspend fun executeSlotInfo(reply: SuSFSCommandReply?) {
        runCatching { configUseCase.loadSlotInfo() }
            .onSuccess { value ->
                mutableState.value = mutableState.value.copy(slotInfo = value)
                reply?.complete(SuSFSCommandResult.SlotInfoValue(value))
            }
            .onFailure { error ->
                reply?.completeExceptionally(error)
                mutableEvents.tryEmit(SuSFSUiEvent.Error(error.message.orEmpty()))
            }
    }
}

internal suspend fun awaitSuSFSCommand(
    viewModel: SuSFSViewModel,
    action: (SuSFSCommandReply) -> SuSFSUiAction,
): SuSFSCommandResult? {
    val reply = CompletableDeferred<SuSFSCommandResult>()
    viewModel.dispatch(action(reply))
    return runCatching { reply.await() }.getOrNull()
}

suspend fun awaitSuSFSBoolean(
    viewModel: SuSFSViewModel,
    action: (SuSFSCommandReply) -> SuSFSUiAction,
): Boolean = (awaitSuSFSCommand(viewModel, action) as? SuSFSCommandResult.BooleanValue)
    ?.value == true

// after a failed read the last known config, with the changes saved since; null when nothing is known
suspend fun awaitSuSFSConfig(
    viewModel: SuSFSViewModel,
    action: (SuSFSCommandReply) -> SuSFSUiAction,
): SuSFSConfig? {
    awaitSuSFSCommand(viewModel, action)
    return viewModel.state.value.config
}

suspend fun awaitSuSFSStatusInfo(
    viewModel: SuSFSViewModel,
    forceRefresh: Boolean,
): SuSFSStatusInfo? = (
    awaitSuSFSCommand(viewModel) { reply ->
        SuSFSUiAction.LoadStatusInfo(forceRefresh, reply)
    } as? SuSFSCommandResult.StatusInfoValue
    )?.value

suspend fun awaitSuSFSSlotInfo(
    viewModel: SuSFSViewModel,
): List<SuSFSSlotInfo>? = (
    awaitSuSFSCommand(viewModel) { reply ->
        SuSFSUiAction.LoadSlotInfo(reply)
    } as? SuSFSCommandResult.SlotInfoValue
    )?.value
