package org.bakasu.bakasu.data.module

import org.bakasu.bakasu.domain.model.InstalledModule
import org.bakasu.bakasu.domain.model.ModuleUpdateMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class ModuleRepositoryTest {
    private fun module(id: String, enabled: Boolean) = InstalledModule(
        id = id,
        name = id,
        author = "",
        version = "1",
        versionCode = 1,
        description = "",
        enabled = enabled,
        update = false,
        remove = false,
        updateJson = "https://example.org/$id.json",
        hasWebUi = false,
        hasActionScript = false,
        metamodule = false,
        actionIconPath = null,
        webUiIconPath = null,
        dirId = id,
        moduleUpdate = null,
    )

    // M2-2: an update check that finishes after the user disabled a module keeps the module disabled
    @Test
    fun updateResultsKeepAStateChangedDuringTheCheck() {
        val checked = listOf(module("a", enabled = true), module("b", enabled = true))
        val current = listOf(module("a", enabled = false), module("b", enabled = true))
        val update = ModuleUpdateMetadata("https://example.org/a.zip", "2", "https://example.org/a.md", 2)

        val merged = withUpdateResults(current, checked, listOf(Result.success(update), Result.success(null)))

        assertEquals(listOf(false, true), merged.map { it.enabled })
        assertEquals(listOf(update, null), merged.map { it.moduleUpdate })
    }
}
