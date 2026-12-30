package org.bakasu.bakasu.data.module

import com.topjohnwu.superuser.io.SuFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.data.network.LocalNetworkPermissionRequiredException
import org.bakasu.bakasu.data.network.NetworkRequestRepository
import org.bakasu.bakasu.data.network.NetworkStatusRepository
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.InstalledModule
import org.bakasu.bakasu.domain.model.InstalledModulesState
import org.bakasu.bakasu.domain.model.ManagerDevice
import org.bakasu.bakasu.domain.model.MetaModuleStatus
import org.bakasu.bakasu.domain.model.ModuleUpdateMetadata
import org.json.JSONArray
import org.json.JSONObject

class ModuleRepository(
    private val networkStatusRepository: NetworkStatusRepository,
    private val networkRequestRepository: NetworkRequestRepository,
    private val ksuCliRepository: KsuCliRepository,
    private val device: ManagerDevice,
) {
    private val refreshMutex = Mutex()

    // one update check at a time: a late answer must not replace a newer one
    private val updateCheckMutex = Mutex()

    // dirIds whose update check is still due; changed under refreshMutex only
    @Volatile
    private var uncheckedModules = emptySet<String>()

    // which update check asked for a module last in vain; changed under updateCheckMutex only
    private val lastFailedCheck = mutableMapOf<UpdateKey, Int>()

    @Volatile
    private var checksEnded = 0
    private val mutableInstalledModules = MutableStateFlow(InstalledModulesState())
    val installedModules: StateFlow<InstalledModulesState> =
        mutableInstalledModules.asStateFlow()

    /** [onListRead]: the list is up to date, the update check that follows can take as long as a server lets it wait. */
    suspend fun refreshInstalledModules(
        manual: Boolean,
        checkUpdates: Boolean,
        onListRead: () -> Unit = {},
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val checksBefore = checksEnded
        val pendingChecks = mutableListOf<InstalledModule>()
        refreshMutex.withLock {
            mutableInstalledModules.update { it.copy(refreshing = true) }
            runCatching {
                val previous = mutableInstalledModules.value.modules.associateBy { it.dirId }
                val modules = parseModules(ksuCliRepository.listModules()).map { module ->
                    if (module.remove || module.updateJson.isBlank()) return@map module
                    val old = previous[module.dirId]?.takeIf { it.id == module.id && it.updateJson == module.updateJson }
                    val changed = old == null || old.remove || old.versionCode != module.versionCode || old.update != module.update
                    if (changed || (checkUpdates && manual)) uncheckedModules += module.dirId
                    if (checkUpdates && module.dirId in uncheckedModules) pendingChecks += module

                    val knownUpdate = old?.moduleUpdate?.takeIf { it.versionCode > module.versionCode }
                    if (knownUpdate == null) module else module.copy(moduleUpdate = knownUpdate)
                }
                val requiresMount = coroutineScope {
                    modules.map { module ->
                        async(Dispatchers.IO) {
                            val directory = "/data/adb/modules/${module.id}"
                            SuFile.open("$directory/system").exists() &&
                                !SuFile.open("$directory/skip_mount").exists() &&
                                !SuFile.open("$directory/disable").exists() &&
                                !SuFile.open("$directory/remove").exists()
                        }
                    }.awaitAll().any { it }
                }
                mutableInstalledModules.value = InstalledModulesState(
                    hasLoaded = true,
                    modules = modules,
                    refreshing = false,
                    hasModuleRequireMount = requiresMount,
                    hasMagisk = ksuCliRepository.hasMagisk(),
                    metaModuleStatus = getMetaModuleStatus(),
                )
            }.onFailure {
                mutableInstalledModules.update { current -> current.copy(refreshing = false) }
            }
        }.onSuccess { onListRead() }.mapCatching {
            updateCheckMutex.withLock {
                // an earlier check may have asked for a module while this one waited, also in vain
                val dueChecks = pendingChecks.filter {
                    manual || (it.dirId in uncheckedModules && (lastFailedCheck[it.updateKey()] ?: 0) <= checksBefore)
                }
                if (dueChecks.isEmpty() || !networkStatusRepository.isAvailable()) return@mapCatching false

                val updateResults = coroutineScope {
                    dueChecks.map { module ->
                        async {
                            checkUpdate(module.updateJson, module.versionCode, forceNetwork = manual)
                                .also { applyUpdateResult(module.updateKey(), it) }
                        }
                    }.awaitAll()
                }
                checksEnded++
                // after an answer a module is due only for a new reason, an uninstall undone for example: it is asked for again
                dueChecks.zip(updateResults) { module, result ->
                    if (result.isFailure) lastFailedCheck[module.updateKey()] = checksEnded
                }
                updateResults.any { it.exceptionOrNull() is LocalNetworkPermissionRequiredException }
            }
        }
    }

    // each answer at once: another server may let the check wait
    private suspend fun applyUpdateResult(key: UpdateKey, result: Result<ModuleUpdateMetadata?>) = refreshMutex.withLock {
        mutableInstalledModules.update { current ->
            current.copy(
                modules = current.modules.map { module ->
                    if (module.updateKey() != key || module.remove) return@map module
                    // not due again: a grant brings a manual refresh, a denial must not ask each time
                    if (result.isSuccess || result.exceptionOrNull() is LocalNetworkPermissionRequiredException) {
                        uncheckedModules -= module.dirId
                    }
                    if (result.isSuccess) module.copy(moduleUpdate = result.getOrNull()) else module
                },
            )
        }
    }

    suspend fun calculateInstalledModuleSize(moduleId: String): Long = withContext(Dispatchers.IO) {
        runCatching {
            val result = ksuCliRepository.getRootShell().newJob()
                .add("/data/adb/ksu/bin/busybox du -sb /data/adb/modules/$moduleId")
                .to(ArrayList(), null)
                .exec()
            if (result.isSuccess) {
                result.out.firstOrNull()?.split('\t')?.firstOrNull()?.toLongOrNull() ?: 0L
            } else {
                0L
            }
        }.getOrDefault(0L)
    }

    fun updateCachedEnabled(moduleId: String, enabled: Boolean) {
        mutableInstalledModules.update { current ->
            current.copy(
                modules = current.modules.map { module ->
                    if (module.dirId == moduleId) module.copy(enabled = enabled) else module
                },
            )
        }
    }

    suspend fun setModuleEnabled(moduleId: String, enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        // not during a refresh: the list it has read would bring the old position back
        refreshMutex.withLock {
            runCatching { check(ksuCliRepository.toggleModule(moduleId, enabled)) }
                .onSuccess { updateCachedEnabled(moduleId, enabled) }
        }
    }

    suspend fun setModuleRemoved(moduleId: String, removed: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(
                if (removed) {
                    ksuCliRepository.uninstallModule(moduleId)
                } else {
                    ksuCliRepository.undoUninstallModule(moduleId)
                },
            )
        }
    }

    suspend fun checkUpdate(
        url: String,
        currentVersionCode: Int,
        forceNetwork: Boolean,
    ): Result<ModuleUpdateMetadata?> {
        if (url.isBlank()) return Result.success(null)
        return networkRequestRepository.fetch(
            url,
            forceNetwork = forceNetwork,
            detectLocalNetworkPermission = device == ManagerDevice.MOBILE,
        ).mapCatching { body ->
            val json = JSONObject(body)
            val onlineVersionCode = json.optInt("versionCode")
            val zipUrl = json.optString("zipUrl")
            if (onlineVersionCode <= currentVersionCode || zipUrl.isBlank()) {
                null
            } else {
                ModuleUpdateMetadata(
                    zipUrl = zipUrl,
                    version = json.optString("version").replace(
                        Regex("[^a-zA-Z0-9.\\-_]"),
                        "_",
                    ),
                    changelog = json.optString("changelog"),
                    versionCode = onlineVersionCode,
                )
            }
        }
    }

    private fun parseModules(raw: String): List<InstalledModule> {
        val array = JSONArray(raw)
        return (0 until array.length()).map { index ->
            val value = array.getJSONObject(index)
            val id = value.getString("id")
            InstalledModule(
                id = id,
                name = value.optString("name"),
                author = value.optString("author", "Unknown"),
                version = value.optString("version", "Unknown"),
                versionCode = value.getIntCompat("versionCode"),
                description = value.optString("description"),
                enabled = value.getBooleanCompat("enabled"),
                update = value.getBooleanCompat("update"),
                remove = value.getBooleanCompat("remove"),
                updateJson = value.optString("updateJson"),
                hasWebUi = value.getBooleanCompat("web"),
                hasActionScript = value.getBooleanCompat("action"),
                metamodule = value.getBooleanCompat("metamodule"),
                actionIconPath = value.optString("actionIcon").takeIf(String::isNotBlank),
                webUiIconPath = value.optString("webuiIcon").takeIf(String::isNotBlank),
                dirId = value.optString("dir_id", id),
                moduleUpdate = null,
            )
        }
    }

    suspend fun getMetaModuleStatus(): MetaModuleStatus = withContext(Dispatchers.IO) {
        val directory = "/data/adb/metamodule"
        when {
            !SuFile.open("$directory/module.prop").exists() -> MetaModuleStatus.MISSING
            SuFile.open("$directory/remove").exists() -> MetaModuleStatus.REMOVED
            SuFile.open("$directory/disable").exists() -> MetaModuleStatus.DISABLED
            else -> MetaModuleStatus.ACTIVE
        }
    }
}

private data class UpdateKey(val dirId: String, val updateJson: String, val versionCode: Int)

private fun InstalledModule.updateKey() = UpdateKey(dirId, updateJson, versionCode)

private fun JSONObject.getBooleanCompat(key: String, default: Boolean = false): Boolean = if (!has(key)) {
    default
} else {
    when (val value = opt(key)) {
        null -> default
        is Boolean -> value
        is String -> value.equals("true", ignoreCase = true) || value == "1"
        is Number -> value.toInt() != 0
        else -> default
    }
}

private fun JSONObject.getIntCompat(key: String, default: Int = 0): Int = if (!has(key)) {
    default
} else {
    when (val value = opt(key)) {
        null -> default
        is Number -> value.toInt()
        is String -> value.toIntOrNull() ?: default
        else -> default
    }
}
