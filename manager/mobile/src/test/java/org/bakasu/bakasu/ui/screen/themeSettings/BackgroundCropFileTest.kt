package org.bakasu.bakasu.ui.screen.themeSettings

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundCropFileTest {
    private val cacheDir: File = Files.createTempDirectory("crop-cache-test").toFile()

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    // a new crop removes the earlier crop outputs instead of leaving one file per crop in the cache
    @Test
    fun newCropFileReplacesEarlierCropOutputs() {
        File(cacheDir, "background_crop_ucrop_1.jpg").writeText("old")
        File(cacheDir, "background_crop_external_2.jpg").writeText("old")
        val other = File(cacheDir, "other.jpg").apply { writeText("keep") }

        val created = newBackgroundCropFile(cacheDir, "background_crop_ucrop")

        assertEquals(setOf(created.name, other.name), cacheDir.list()!!.toSet())
    }
}
