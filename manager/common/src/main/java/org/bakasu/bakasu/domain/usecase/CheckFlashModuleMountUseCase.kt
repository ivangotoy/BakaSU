package org.bakasu.bakasu.domain.usecase

import org.bakasu.bakasu.data.flash.FlashRepository
import org.bakasu.bakasu.data.module.ModuleRepository
import org.bakasu.bakasu.domain.model.MetaModuleStatus

class CheckFlashModuleMountUseCase(
    private val repository: FlashRepository,
    private val moduleRepository: ModuleRepository,
) {
    /** True when the module has files to mount and no active metamodule mounts them. */
    suspend operator fun invoke(uri: String) = repository.moduleNeedsMount(uri) && metaModuleMissing()

    suspend fun metaModuleMissing() = moduleRepository.getMetaModuleStatus() != MetaModuleStatus.ACTIVE
}
