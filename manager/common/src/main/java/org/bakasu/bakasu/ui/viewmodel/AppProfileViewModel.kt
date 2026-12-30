package org.bakasu.bakasu.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bakasu.bakasu.domain.model.AppControlAction
import org.bakasu.bakasu.domain.model.AppProfile
import org.bakasu.bakasu.domain.model.InstalledAppGroup
import org.bakasu.bakasu.domain.model.ManagerDevice
import org.bakasu.bakasu.domain.model.WEBVIEW_ZYGOTE_UID
import org.bakasu.bakasu.domain.usecase.ControlAppUseCase
import org.bakasu.bakasu.domain.usecase.GetAppProfileUseCase
import org.bakasu.bakasu.domain.usecase.GetAppSepolicyUseCase
import org.bakasu.bakasu.domain.usecase.GetDefaultUmountModulesUseCase
import org.bakasu.bakasu.domain.usecase.GetSuperUserAppGroupUseCase
import org.bakasu.bakasu.domain.usecase.SetAppProfileUseCase
import org.bakasu.bakasu.domain.usecase.SetAppSepolicyUseCase
import org.bakasu.bakasu.domain.usecase.ValidateSepolicyUseCase

data class AppProfileUiState(
    val appGroup: InstalledAppGroup? = null,
    val profile: AppProfile? = null,
    val defaultUmountModules: Boolean = true,
    val isLoading: Boolean = true,
    val sepolicyValid: Boolean = true,
    // Tells the page of a refusal that came before it had shown the change.
    val refusedSaves: Int = 0,
)

sealed interface AppProfileUiAction {
    data object Load : AppProfileUiAction
    data class Save(val profile: AppProfile) : AppProfileUiAction
    data class ControlApp(val action: AppControlAction) : AppProfileUiAction
    data class ValidateSepolicy(val rules: String) : AppProfileUiAction
}

sealed interface AppProfileUiEvent {
    data object Saved : AppProfileUiEvent
    data object ForceStopped : AppProfileUiEvent
    data class Error(val cause: Throwable? = null) : AppProfileUiEvent
    data object SepolicyUpdateFailed : AppProfileUiEvent
}

class AppProfileViewModel(
    private val uid: Int,
    private val packageName: String,
    private val getAppGroup: GetSuperUserAppGroupUseCase,
    private val getProfile: GetAppProfileUseCase,
    private val getDefaultUmountModules: GetDefaultUmountModulesUseCase,
    private val setProfile: SetAppProfileUseCase,
    private val getSepolicy: GetAppSepolicyUseCase,
    private val setSepolicy: SetAppSepolicyUseCase,
    private val controlApp: ControlAppUseCase,
    private val validateSepolicy: ValidateSepolicyUseCase,
    private val device: ManagerDevice,
) : ViewModel() {
    private val mutableState = MutableStateFlow(AppProfileUiState())
    val state: StateFlow<AppProfileUiState> = mutableState.asStateFlow()

    private val mutableEvents = MutableSharedFlow<AppProfileUiEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<AppProfileUiEvent> = mutableEvents.asSharedFlow()
    private var validationJob: Job? = null
    private val saveMutex = Mutex()

    // The profile last loaded or saved; the page is ahead of it while saves are pending.
    private var activeProfile: AppProfile? = null
    private var pendingSaves = 0
    private var acceptedSaves = 0

    init {
        dispatch(AppProfileUiAction.Load)
    }

    fun dispatch(action: AppProfileUiAction) {
        when (action) {
            AppProfileUiAction.Load -> viewModelScope.launch {
                val acceptedBefore = acceptedSaves
                mutableState.update { it.copy(isLoading = true) }
                runCatching {
                    val profile = getProfile(packageName, uid)
                    val isSpecial = uid == WEBVIEW_ZYGOTE_UID
                    val loadedProfile = if (isSpecial) {
                        profile.copy(allowSu = false)
                    } else if (profile.allowSu) {
                        profile.copy(
                            rules = runCatching { getSepolicy(packageName) }
                                .getOrDefault(profile.rules),
                        )
                    } else {
                        profile
                    }
                    Triple(
                        getAppGroup(uid, packageName),
                        loadedProfile,
                        runCatching { getDefaultUmountModules() }
                            .getOrDefault(profile.umountModules),
                    )
                }.onSuccess { (group, profile, defaultUmountModules) ->
                    // Pending saves come from a page that has not shown what was read: rules it lacks were not cleared.
                    while (isActive && pendingSaves > 0) saveMutex.withLock { }
                    // A save accepted since then is newer than what was read.
                    if (acceptedSaves == acceptedBefore) activeProfile = profile
                    mutableState.value = AppProfileUiState(
                        appGroup = group,
                        profile = activeProfile,
                        defaultUmountModules = defaultUmountModules,
                        isLoading = false,
                        refusedSaves = mutableState.value.refusedSaves,
                    )
                }.onFailure { error ->
                    mutableState.update { it.copy(isLoading = false) }
                    mutableEvents.tryEmit(AppProfileUiEvent.Error(error))
                }
            }

            is AppProfileUiAction.Save -> {
                val isSpecial = uid == WEBVIEW_ZYGOTE_UID
                val profileToSave = if (isSpecial) {
                    action.profile.copy(allowSu = false)
                } else {
                    action.profile
                }
                mutableState.update { it.copy(profile = profileToSave) }
                pendingSaves++
                viewModelScope.launch {
                    saveMutex.withLock {
                        if (!isSpecial) {
                            val sepolicyKey = profileToSave.rootTemplate ?: profileToSave.name
                            // Empty rules are written only over known ones: they may just not have been read.
                            val hadRules = activeProfile?.let {
                                it.rules.isNotEmpty() && (it.rootTemplate ?: it.name) == sepolicyKey
                            } == true
                            if (profileToSave.allowSu && !profileToSave.rootUseDefault &&
                                (profileToSave.rules.isNotEmpty() || hadRules) &&
                                !setSepolicy(sepolicyKey, profileToSave.rules)
                            ) {
                                rollbackIfLast()
                                mutableEvents.emit(AppProfileUiEvent.SepolicyUpdateFailed)
                                return@withLock
                            }
                        }
                        runCatching { setProfile(profileToSave) }
                            .onSuccess { saved ->
                                if (saved) {
                                    pendingSaves--
                                    acceptedSaves++
                                    activeProfile = profileToSave
                                    mutableEvents.tryEmit(AppProfileUiEvent.Saved)
                                } else {
                                    rollbackIfLast()
                                    mutableEvents.tryEmit(AppProfileUiEvent.Error())
                                }
                            }
                            .onFailure {
                                rollbackIfLast()
                                mutableEvents.tryEmit(AppProfileUiEvent.Error(it))
                            }
                    }
                }
            }

            is AppProfileUiAction.ControlApp -> viewModelScope.launch {
                controlApp(packageName, uid, action.action)
                    .onSuccess {
                        if (device == ManagerDevice.WEAR && action.action == AppControlAction.FORCE_STOP) {
                            mutableEvents.emit(AppProfileUiEvent.ForceStopped)
                        }
                    }
                    .onFailure { mutableEvents.tryEmit(AppProfileUiEvent.Error(it)) }
            }

            is AppProfileUiAction.ValidateSepolicy -> {
                validationJob?.cancel()
                mutableState.update { it.copy(sepolicyValid = false) }
                validationJob = viewModelScope.launch {
                    val valid = runCatching { validateSepolicy(action.rules) }.getOrDefault(false)
                    mutableState.update { it.copy(sepolicyValid = valid) }
                }
            }
        }
    }

    private fun rollbackIfLast() {
        pendingSaves--
        if (pendingSaves == 0) {
            mutableState.update { it.copy(profile = activeProfile, refusedSaves = it.refusedSaves + 1) }
        }
    }
}
