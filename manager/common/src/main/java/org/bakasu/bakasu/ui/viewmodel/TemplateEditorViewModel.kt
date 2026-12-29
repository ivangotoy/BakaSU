package org.bakasu.bakasu.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bakasu.bakasu.domain.model.ProfileTemplate
import org.bakasu.bakasu.domain.model.ProfileTemplateException
import org.bakasu.bakasu.domain.model.ProfileTemplateFailure
import org.bakasu.bakasu.domain.usecase.DeleteProfileTemplateUseCase
import org.bakasu.bakasu.domain.usecase.GetProfileTemplateUseCase
import org.bakasu.bakasu.domain.usecase.SaveProfileTemplateUseCase

data class TemplateEditorUiState(
    val template: ProfileTemplate = ProfileTemplate(),
    val loading: Boolean = true,
    val loadFailure: ProfileTemplateFailure? = null,
    val readOnly: Boolean = true,
    val isCreation: Boolean = false,
    val dirty: Boolean = false,
    val saving: Boolean = false,
)

sealed interface TemplateEditorUiAction {
    data object Load : TemplateEditorUiAction
    data object Resumed : TemplateEditorUiAction
    data class Update(val template: ProfileTemplate, val autoSave: Boolean = false) : TemplateEditorUiAction

    data object Save : TemplateEditorUiAction
    data object Delete : TemplateEditorUiAction
}

sealed interface TemplateEditorUiEvent {
    data object Saved : TemplateEditorUiEvent
    data object Deleted : TemplateEditorUiEvent
    data class Error(val reason: ProfileTemplateFailure) : TemplateEditorUiEvent
}

class TemplateEditorViewModel(
    private val templateId: String,
    private val readOnly: Boolean,
    private val isCreation: Boolean,
    private val getTemplate: GetProfileTemplateUseCase,
    private val saveTemplate: SaveProfileTemplateUseCase,
    private val deleteTemplate: DeleteProfileTemplateUseCase,
    private val applicationScope: CoroutineScope,
) : ViewModel() {
    private val mutableState = MutableStateFlow(
        TemplateEditorUiState(readOnly = readOnly, isCreation = isCreation),
    )
    private val mutableEvents = MutableSharedFlow<TemplateEditorUiEvent>(extraBufferCapacity = 1)

    val state: StateFlow<TemplateEditorUiState> = mutableState.asStateFlow()
    val events: SharedFlow<TemplateEditorUiEvent> = mutableEvents.asSharedFlow()
    private val saveMutex = Mutex()
    private var autoSaveJob: Job? = null
    private var saveJob: Job? = null
    private var saved = false
    private var deleted = false
    private var savedTemplate: ProfileTemplate? = null

    init {
        dispatch(TemplateEditorUiAction.Load)
    }

    fun dispatch(action: TemplateEditorUiAction) {
        when (action) {
            TemplateEditorUiAction.Load -> load()

            // also a page that was closing after Save and has been opened again
            TemplateEditorUiAction.Resumed -> saved = false

            is TemplateEditorUiAction.Update -> {
                mutableState.update { it.copy(template = action.template, dirty = action.template != savedTemplate) }
                // a page opened again before it has closed keeps this view model: a new edit can be saved again
                if (action.template != savedTemplate) saved = false
                if (action.autoSave && !readOnly && !isCreation) scheduleAutoSave()
            }

            TemplateEditorUiAction.Save -> if (!saved && saveJob?.isActive != true) {
                autoSaveJob?.cancel()
                save(create = isCreation)
            }

            TemplateEditorUiAction.Delete -> viewModelScope.launch {
                autoSaveJob?.cancel()
                deleteTemplate(mutableState.value.template.id).fold(
                    onSuccess = {
                        deleted = true
                        // unheard while the page is rebuilt: it would stay open on a template that is gone
                        mutableEvents.subscriptionCount.first { it > 0 }
                        mutableEvents.tryEmit(TemplateEditorUiEvent.Deleted)
                    },
                    onFailure = { mutableEvents.tryEmit(TemplateEditorUiEvent.Error(it.toFailure())) },
                )
            }
        }
    }

    private fun load() {
        if (isCreation) {
            mutableState.update {
                it.copy(
                    template = ProfileTemplate(id = templateId),
                    loading = false,
                    loadFailure = null,
                )
            }
            return
        }
        viewModelScope.launch {
            mutableState.update { it.copy(loading = true, loadFailure = null) }
            getTemplate(templateId).fold(
                onSuccess = { template ->
                    savedTemplate = template
                    mutableState.update {
                        it.copy(template = template, loading = false, loadFailure = null, dirty = false)
                    }
                },
                onFailure = { error ->
                    mutableState.update {
                        it.copy(loading = false, loadFailure = error.toFailure())
                    }
                },
            )
        }
    }

    private fun scheduleAutoSave() {
        autoSaveJob?.cancel()
        // outlives the page, or the last edit is lost when the page is left at once
        autoSaveJob = applicationScope.launch(Dispatchers.Main.immediate) {
            delay(AUTO_SAVE_DEBOUNCE_MILLIS.milliseconds)
            // an edit made while the template was being deleted must not bring it back
            if (!deleted) persist(create = false, emitSuccess = false)
        }
    }

    private fun save(create: Boolean) {
        saveJob = viewModelScope.launch {
            persist(create, true)
        }
    }

    private suspend fun persist(create: Boolean, emitSuccess: Boolean) {
        saveMutex.withLock {
            val template = mutableState.value.template
            mutableState.update { it.copy(saving = true) }
            try {
                saveTemplate(template, create).fold(
                    onSuccess = {
                        savedTemplate = template
                        mutableState.update { it.copy(dirty = it.template != template) }
                        if (emitSuccess) {
                            // unheard while the page is rebuilt: it stays open and Save has to work again
                            saved = mutableEvents.subscriptionCount.value > 0
                            mutableEvents.tryEmit(TemplateEditorUiEvent.Saved)
                        }
                    },
                    onFailure = { mutableEvents.tryEmit(TemplateEditorUiEvent.Error(it.toFailure())) },
                )
            } finally {
                mutableState.update { it.copy(saving = false) }
            }
        }
    }

    private fun Throwable.toFailure(): ProfileTemplateFailure = (this as? ProfileTemplateException)?.reason
        ?: ProfileTemplateFailure.Command(message.orEmpty())

    private companion object {
        const val AUTO_SAVE_DEBOUNCE_MILLIS = 300L
    }
}
