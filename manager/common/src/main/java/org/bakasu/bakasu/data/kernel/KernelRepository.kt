package org.bakasu.bakasu.data.kernel

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bakasu.bakasu.Natives
import org.bakasu.bakasu.Natives.KernelPatchImplementation
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.data.system.isSELinuxPermissive
import org.bakasu.bakasu.domain.model.KernelFeatureSettings
import org.bakasu.bakasu.domain.model.KernelStatus
import org.bakasu.bakasu.domain.model.ManagerRecord
import org.bakasu.bakasu.domain.model.ManagerRuntimeInfo
import org.bakasu.bakasu.getKernelVersion

class KernelRepository(
    private val application: Application,
    private val ksuCliRepository: KsuCliRepository,
) {
    suspend fun getStatus(): KernelStatus = withContext(Dispatchers.IO) {
        val kernelVersion = getKernelVersion()
        val isManager = runCatching { Natives.isManager }.getOrDefault(false)
        val ksuVersion = if (isManager) Natives.version else null
        val kernelUapi = if (isManager) Natives.kernelUAPIVersion else null
        val managerUapi = runCatching { Natives.managerUAPIVersion }.getOrDefault(1)
        val fullVersion = runCatching { Natives.getFullVersion() }.getOrDefault("Unknown")
        val isRootAvailable = runCatching { ksuCliRepository.rootAvailable() }.getOrDefault(false)
        KernelStatus(
            isManager = isManager,
            ksuVersion = ksuVersion,
            managerUAPIVersion = managerUapi,
            kernelUAPIVersion = kernelUapi,
            ksuFullVersion = "$fullVersion (${Natives.version}/$kernelUapi)",
            lkmMode = ksuVersion?.let { if (kernelVersion.isGKI()) Natives.isLkmMode else null },
            kernelVersion = kernelVersion,
            isRootAvailable = isRootAvailable,
            isFullFeatured = isRootAvailable && runCatching { Natives.isFullFeatured() }
                .getOrDefault(false),
            isSELinuxPermissive = runCatching { isSELinuxPermissive() }.getOrDefault(false),
            isOfficialSignature = runCatching {
                ksuCliRepository.isOfficialSignature(application.packageResourcePath)
            }.getOrDefault(false),
            kernelPatchImplementation = runCatching {
                Natives.getKernelPatchImplementation()
            }.getOrDefault(KernelPatchImplementation.NONE),
            hookType = runCatching { Natives.getHookType() }.getOrDefault(""),
            isSafeMode = runCatching { Natives.isSafeMode }.getOrDefault(false),
            isLateLoadMode = runCatching { Natives.isLateLoadMode }.getOrDefault(false),
            isPrBuild = runCatching { Natives.isPrBuild }.getOrDefault(false),
            isDynamicManagerSupported = runCatching { Natives.isDynamicManagerSupported }.getOrDefault(false),
        )
    }

    suspend fun getManagerRuntimeInfo(): ManagerRuntimeInfo = withContext(Dispatchers.IO) {
        ManagerRuntimeInfo(
            managers = runCatching { Natives.getManagersList()?.managers.orEmpty() }
                .getOrDefault(emptyList())
                .map { ManagerRecord(it.uid, it.signatureIndex) },
            dynamicSignatureEnabled = runCatching {
                Natives.getDynamicManager()?.isValid() == true
            }.getOrDefault(false),
        )
    }

    suspend fun getFeatureSettings(): KernelFeatureSettings = withContext(Dispatchers.IO) {
        KernelFeatureSettings(
            suEnabled = runCatching { Natives.isSuEnabled() }.getOrDefault(false),
            kernelUmountEnabled = runCatching { Natives.isKernelUmountEnabled() }.getOrDefault(false),
            suLogEnabled = runCatching { Natives.isSuLogEnabled() }.getOrDefault(false),
            selinuxHideEnabled = runCatching { Natives.isSelinuxHideEnabled() }.getOrDefault(false),
            defaultUmountModules = runCatching { Natives.isDefaultUmountModules() }.getOrDefault(
                false,
            ),
        )
    }

    suspend fun setSuEnabled(enabled: Boolean, save: Boolean = true): Boolean = if (save) {
        saveFeature("su_compat", enabled, Natives::isSuEnabled, Natives::setSuEnabled)
    } else {
        ksuCliRepository.changeFeature { Natives.setSuEnabled(enabled) }
    }

    suspend fun setKernelUmountEnabled(enabled: Boolean): Boolean =
        saveFeature("kernel_umount", enabled, Natives::isKernelUmountEnabled, Natives::setKernelUmountEnabled)

    // the page shows the saved value of this one: a failed save goes back to it
    suspend fun setShellSuAdbOnlyEnabled(enabled: Boolean): Boolean = saveFeature("shell_su_adb_only", enabled, { null }) {
        ksuCliRepository.execKsud("feature set shell_su_adb_only ${if (it) 1 else 0}", true)
    }

    suspend fun setSuLogEnabled(enabled: Boolean): Boolean =
        saveFeature("sulog", enabled, Natives::isSuLogEnabled, Natives::setSuLogEnabled)

    // null: the change was not saved and is taken back
    suspend fun setSelinuxHideEnabled(enabled: Boolean): Int? = ksuCliRepository.changeFeature {
        Natives.setSelinuxHideEnabled(enabled).takeIf {
            ksuCliRepository.saveFeature("selinux_hide") { saved -> Natives.setSelinuxHideEnabled(saved) }
        }
    }

    suspend fun setDefaultUmountModules(enabled: Boolean): Boolean = withContext(Dispatchers.IO) { Natives.setDefaultUmountModules(enabled) }

    fun isLateLoadMode(): Boolean = runCatching { Natives.isLateLoadMode }.getOrDefault(false)

    // a change that is not saved is gone after a reboot: take it back and report it as failed
    private suspend fun saveFeature(
        feature: String,
        enabled: Boolean,
        isEnabled: () -> Boolean?,
        set: (Boolean) -> Boolean,
    ): Boolean = ksuCliRepository.changeFeature {
        val old = isEnabled()
        set(enabled) && ksuCliRepository.saveFeature(feature, old) { set(it) }
    }
}
