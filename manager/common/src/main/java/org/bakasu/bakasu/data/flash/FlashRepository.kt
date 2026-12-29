package org.bakasu.bakasu.data.flash

import android.app.Application
import android.net.Uri
import androidx.core.net.toUri
import com.topjohnwu.superuser.io.SuFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.R
import org.bakasu.bakasu.data.file.ModuleFileRepository
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.FlashOperation
import org.bakasu.bakasu.domain.model.FlashOperationUpdate
import org.bakasu.bakasu.domain.model.FlashProgress
import org.bakasu.bakasu.domain.model.InstallEnvironment
import org.bakasu.bakasu.domain.model.KernelFlashSession
import org.bakasu.bakasu.getKernelVersion

class FlashRepository(
    private val application: Application,
    private val applicationScope: CoroutineScope,
    private val moduleFileRepository: ModuleFileRepository,
    private val ksuCliRepository: KsuCliRepository,
) {
    private val workerState = HorizonKernelState()
    private val mutableSession = MutableStateFlow(KernelFlashSession())
    val kernelFlashSession: StateFlow<KernelFlashSession> = mutableSession.asStateFlow()
    private val mutableInstallEnvironment = MutableStateFlow<InstallEnvironment?>(null)
    val installEnvironment: StateFlow<InstallEnvironment?> =
        mutableInstallEnvironment.asStateFlow()
    private var observationJob: Job? = null
    private var worker: HorizonKernelWorker? = null
    private val installEnvironmentMutex = Mutex()

    private companion object {
        const val FINISHED_RUNS_KEPT = 4
    }

    /**
     * A new kernel flash screen joins a running flash of the same zip and slot, and otherwise flashes
     * it again. [reattach] is set by a screen that already started this flash before a recreation: it
     * shows that run, running or finished, and never flashes again; when that run is not known any
     * more (process death) it gets an error instead of a new flash.
     *
     * Only one flash runs at a time: while another zip or slot is flashed, the request is refused, the
     * running flash keeps the session and the text for the user is returned. Otherwise returns null.
     */
    fun startKernelFlash(uri: String, selectedSlot: String?, skipKsud: Boolean = false, reattach: Boolean = false): String? {
        val current = mutableSession.value
        val sameRequest = current.requestUri == uri && current.selectedSlot == selectedSlot && worker != null
        if (sameRequest && (reattach || worker?.isAlive == true)) return null
        if (worker?.isAlive == true) return application.resources.getString(R.string.kernel_flash_running)
        if (reattach) {
            observationJob?.cancel()
            mutableSession.value = KernelFlashSession(
                requestUri = uri,
                selectedSlot = selectedSlot,
                progress = FlashProgress(error = application.resources.getString(R.string.horizon_unknown_error)),
            )
            return null
        }
        workerState.reset()
        mutableSession.value = KernelFlashSession(
            requestUri = uri,
            selectedSlot = selectedSlot,
            progress = FlashProgress(),
        )
        observationJob?.cancel()
        observationJob = applicationScope.launch {
            workerState.state.collectLatest { progress ->
                mutableSession.update {
                    it.copy(progress = progress, fullLog = workerState.getFullLog())
                }
            }
        }
        worker = HorizonKernelWorker(
            context = application,
            state = workerState,
            ksuCliRepository = ksuCliRepository,
            slot = selectedSlot,
            skipKsud = skipKsud,
        ).also {
            it.uri = uri.toUri()
            it.start()
        }
        return null
    }

    suspend fun getInstallEnvironment(forceRefresh: Boolean = false): InstallEnvironment {
        if (!forceRefresh) mutableInstallEnvironment.value?.let { return it }
        return installEnvironmentMutex.withLock {
            if (!forceRefresh) mutableInstallEnvironment.value?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                val abDevice = runCatching { ksuCliRepository.isAbDevice() }.getOrDefault(false)
                InstallEnvironment(
                    rootAvailable = runCatching { ksuCliRepository.rootAvailable() }.getOrDefault(
                        false,
                    ),
                    isGki = runCatching { getKernelVersion().isGKI() }.getOrDefault(false),
                    isAbDevice = abDevice,
                    currentKmi = runCatching { ksuCliRepository.getCurrentKmi() }.getOrDefault(""),
                    defaultPartition = runCatching { ksuCliRepository.getDefaultPartition() }.getOrDefault(
                        "boot",
                    ),
                    availablePartitions = runCatching { ksuCliRepository.getAvailablePartitions() }.getOrDefault(
                        emptyList(),
                    ),
                    activeSlotSuffix = runCatching { ksuCliRepository.getSlotSuffix(false) }.getOrDefault(
                        "",
                    ),
                    inactiveSlotSuffix = if (abDevice) {
                        runCatching { ksuCliRepository.getSlotSuffix(true) }.getOrDefault("")
                    } else {
                        ""
                    },
                    supportedKmis = runCatching { ksuCliRepository.getSupportedKmis() }.getOrDefault(
                        emptyList(),
                    ),
                )
            }.also { mutableInstallEnvironment.value = it }
        }
    }

    /**
     * One run per operation. An execute while the same operation runs joins that run instead of
     * starting it again (a Flash screen recreated by a configuration change, or a second route for the
     * same zip), and every observer gets the whole output from the start. [reattach] is set by a screen
     * that already started this operation: it also gets a run that finished while no screen observed
     * it, and it never starts a new run (after process death the result is unknown: code -1).
     */
    fun execute(operation: FlashOperation, reattach: Boolean = false): Flow<FlashOperationUpdate> {
        val run = synchronized(runLock) {
            runningOperations[operation]
                ?: finishedOperations[operation]?.takeIf { reattach }
                ?: if (reattach) null else OperationRun().also { start(operation, it) }
        } ?: return flowOf(FlashOperationUpdate.Completed(showReboot = false, code = -1))
        return flow {
            var sent = 0
            emitAll(
                run.state.transformWhile { state ->
                    while (sent < state.updates.size) emit(state.updates[sent++])
                    !state.done
                },
            )
        }
    }

    private class OperationRun {
        val state = MutableStateFlow(OperationRunState())
    }

    private data class OperationRunState(
        val updates: List<FlashOperationUpdate> = emptyList(),
        val done: Boolean = false,
    )

    private val runLock = Any()
    private val runningOperations = HashMap<FlashOperation, OperationRun>()
    private val finishedOperations = object : LinkedHashMap<FlashOperation, OperationRun>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FlashOperation, OperationRun>?) = size > FINISHED_RUNS_KEPT
    }

    private fun start(operation: FlashOperation, run: OperationRun) {
        runningOperations[operation] = run
        val append: (FlashOperationUpdate) -> Unit = { update ->
            run.state.update { if (it.done) it else it.copy(updates = it.updates + update) }
        }
        val onStdout: (String) -> Unit = { append(FlashOperationUpdate.Output(it)) }
        val onStderr: (String) -> Unit = { append(FlashOperationUpdate.ErrorOutput(it)) }
        val onFinish: (Boolean, Int) -> Unit = { showReboot, code ->
            append(FlashOperationUpdate.Completed(showReboot, code))
        }

        applicationScope.launch(Dispatchers.IO) {
            try {
                when (operation) {
                    is FlashOperation.Boot -> ksuCliRepository.installBoot(
                        application,
                        operation.bootUri?.let(Uri::parse),
                        operation.lkm,
                        operation.ota,
                        operation.partition,
                        operation.allowShell,
                        operation.enableAdb,
                        operation.forceBackup,
                        onFinish,
                        onStdout,
                        onStderr,
                    )

                    is FlashOperation.Module -> ksuCliRepository.flashModule(
                        application,
                        operation.uri.toUri(),
                        onFinish,
                        onStdout,
                        onStderr,
                    )

                    FlashOperation.Restore -> ksuCliRepository.restoreBoot(
                        onFinish,
                        onStdout,
                        onStderr,
                    )

                    FlashOperation.Uninstall -> ksuCliRepository.uninstallPermanently(
                        onFinish,
                        onStdout,
                        onStderr,
                    )
                }
            } catch (error: Throwable) {
                append(FlashOperationUpdate.ErrorOutput(error.message.orEmpty()))
                append(FlashOperationUpdate.Completed(showReboot = false, code = -1))
            } finally {
                synchronized(runLock) {
                    runningOperations.remove(operation)
                    finishedOperations.remove(operation)
                    finishedOperations[operation] = run
                }
                run.state.update { it.copy(done = true) }
            }
        }
    }

    suspend fun moduleNeedsMount(uri: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val parsedUri = uri.toUri()
            val moduleId = moduleFileRepository.extractModuleId(parsedUri.toString())
                ?: return@runCatching false
            val oldSystem = SuFile.open("/data/adb/modules/$moduleId/system")
            val updatedSystem = SuFile.open("/data/adb/modules_update/$moduleId/system")
            oldSystem.isDirectory || updatedSystem.isDirectory
        }.getOrDefault(false)
    }
}
