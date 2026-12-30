package org.bakasu.bakasu.ui.viewmodel

import androidx.lifecycle.SavedStateHandle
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
import kotlinx.coroutines.launch
import org.bakasu.bakasu.domain.model.ModuleActionUpdate
import org.bakasu.bakasu.domain.usecase.ExecuteModuleActionUseCase
import org.bakasu.bakasu.domain.usecase.SaveModuleActionLogUseCase

data class ExecuteModuleActionUiState(
    val output: String = "",
    val running: Boolean = true,
    val successful: Boolean? = null,
    val interrupted: Boolean = false,
)

sealed interface ExecuteModuleActionUiAction {
    data object Execute : ExecuteModuleActionUiAction
    data object SaveLog : ExecuteModuleActionUiAction
}

sealed interface ExecuteModuleActionUiEvent {
    data class Completed(val successful: Boolean) : ExecuteModuleActionUiEvent
    data class LogSaved(val path: String) : ExecuteModuleActionUiEvent
    data class Error(val message: String) : ExecuteModuleActionUiEvent
}

class ExecuteModuleActionViewModel(
    private val moduleId: String,
    private val executeModuleAction: ExecuteModuleActionUseCase,
    private val saveModuleActionLog: SaveModuleActionLogUseCase,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ExecuteModuleActionUiState())
    private val mutableEvents =
        MutableSharedFlow<ExecuteModuleActionUiEvent>(extraBufferCapacity = 1)
    private val log = StringBuilder()
    private var actionJob: Job? = null

    val state: StateFlow<ExecuteModuleActionUiState> = mutableState.asStateFlow()
    val events: SharedFlow<ExecuteModuleActionUiEvent> = mutableEvents.asSharedFlow()

    init {
        // set on a page that came back after Android ended the app: it must not run the action again
        execute(restored = savedState[RUNNING])
    }

    fun dispatch(action: ExecuteModuleActionUiAction) {
        when (action) {
            ExecuteModuleActionUiAction.Execute -> execute(restored = null)
            ExecuteModuleActionUiAction.SaveLog -> saveLog()
        }
    }

    private fun execute(restored: Boolean?) {
        if (actionJob?.isActive == true) return
        if (restored == null) savedState[RUNNING] = true
        log.clear()
        // a run that had ended keeps its result
        mutableState.value = ExecuteModuleActionUiState(successful = if (restored == false) savedState[SUCCESSFUL] else null)
        actionJob = viewModelScope.launch {
            executeModuleAction(moduleId, reattach = restored != null).collect { update ->
                when (update) {
                    is ModuleActionUpdate.Output -> appendOutput(update.text, update.isError)

                    is ModuleActionUpdate.Completed -> {
                        savedState[RUNNING] = false
                        savedState[SUCCESSFUL] = update.successful
                        mutableState.update { it.copy(running = false, successful = update.successful) }
                        mutableEvents.emit(ExecuteModuleActionUiEvent.Completed(update.successful))
                    }
                }
            }
            mutableState.update { if (it.running) it.copy(running = false, interrupted = restored == true) else it }
        }
    }

    private fun appendOutput(text: String, isError: Boolean) {
        val line = "$text\n"
        log.append(line)
        if (isError) return
        mutableState.update { current ->
            val output =
                if (line.startsWith(CLEAR_SCREEN)) line.removePrefix(CLEAR_SCREEN) else current.output + line
            current.copy(output = output)
        }
    }

    private fun saveLog() {
        if (mutableState.value.running) return
        viewModelScope.launch {
            saveModuleActionLog(log.toString())
                .onSuccess { mutableEvents.tryEmit(ExecuteModuleActionUiEvent.LogSaved(it)) }
                .onFailure { mutableEvents.tryEmit(ExecuteModuleActionUiEvent.Error(it.message.orEmpty())) }
        }
    }

    private companion object {
        const val RUNNING = "running"
        const val SUCCESSFUL = "successful"
        const val CLEAR_SCREEN = "\u001B[H\u001B[J"
    }
}
