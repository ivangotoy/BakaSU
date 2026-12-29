package org.bakasu.bakasu.data.module

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.ModuleActionUpdate

class ModuleActionRepository(
    private val ksuCliRepository: KsuCliRepository,
    private val applicationScope: CoroutineScope,
) {
    private val runs = HashMap<String, MutableSharedFlow<ModuleActionUpdate>>()

    /**
     * An execute while the action of the same module runs joins that run and gets its output from the
     * start. [reattach] never starts a run: without a running one the flow is empty.
     */
    fun execute(moduleId: String, reattach: Boolean = false): Flow<ModuleActionUpdate> {
        val run = synchronized(runs) {
            runs[moduleId] ?: if (reattach) null else start(moduleId)
        } ?: return emptyFlow()
        return run.transformWhile { update ->
            emit(update)
            update !is ModuleActionUpdate.Completed
        }
    }

    private fun start(moduleId: String): MutableSharedFlow<ModuleActionUpdate> {
        val run = MutableSharedFlow<ModuleActionUpdate>(replay = Int.MAX_VALUE)
        runs[moduleId] = run
        applicationScope.launch(Dispatchers.IO) {
            val successful = runCatching {
                ksuCliRepository.runModuleAction(
                    moduleId = moduleId,
                    onStdout = { run.tryEmit(ModuleActionUpdate.Output(it)) },
                    onStderr = { run.tryEmit(ModuleActionUpdate.Output(it, isError = true)) },
                )
            }.getOrDefault(false)
            synchronized(runs) { runs.remove(moduleId) }
            run.tryEmit(ModuleActionUpdate.Completed(successful))
        }
        return run
    }

    suspend fun saveLog(content: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val date = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.getDefault()).format(Date())
            val file = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "KernelSU_module_action_log_$date.log",
            )
            file.writeText(content)
            file.absolutePath
        }
    }
}
