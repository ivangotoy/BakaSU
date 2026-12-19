package org.bakasu.bakasu.data.download

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadTargetTest {
    private val dir: File = Files.createTempDirectory("download-target-test").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    // two downloads of one name started together get two files: neither writes into, nor deletes, the other's
    @Test
    fun sameNameDownloadsStartedTogetherGetDifferentFiles() {
        val first = reserveDownloadTarget(dir, "module.zip")
        val second = reserveDownloadTarget(dir, "module.zip")

        assertEquals("module.zip", first.name)
        assertEquals("module (1).zip", second.name)
        assertTrue(first.isFile)
    }
}
