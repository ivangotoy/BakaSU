package org.bakasu.bakasu.data.kernel

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.UmountPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UmountRepositoryTest {
    private val dir: File = Files.createTempDirectory("umount-repository-test").toFile()
    private val saved = File(dir, "saved")
    private val used = File(dir, "used")

    private val context = object : ContextWrapper(null) {
        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = dir.path }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    // made-up ksud: `debug su` is the root shell, a path added to the saved list or to the kernel is written to a file;
    // the given parts end with an error
    private fun repository(saveFails: Boolean = false, kernelRefuses: Boolean = false, listFails: Boolean = false): UmountRepository {
        File(dir, System.mapLibraryName("ksud")).apply {
            writeText(
                $$"""
                #!/bin/sh
                cd "${0%/*}" || exit 1
                case "$1 $2 $3" in
                "debug su "*) exec sh ;;
                *" list"*) $$listFails && exit 1; echo "[]" ;;
                "umount-config add "*) $$saveFails && exit 1; echo "$3 $5" > saved ;;
                "umount-config "*) rm -f saved ;;
                "kernel umount add") $$kernelRefuses && exit 1; echo "$4 $6" > used ;;
                "kernel umount "*) rm -f used ;;
                esac
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        return UmountRepository(KsuCliRepository(context))
    }

    @Test(timeout = 30_000)
    fun addedPathIsSavedAndUsed() {
        val repository = repository()

        val result = runBlocking { repository.add("/system/etc/hosts", 2) }

        assertTrue(result.isSuccess)
        assertEquals("/system/etc/hosts 2", saved.readText().trim())
        assertEquals("/system/etc/hosts 2", used.readText().trim())
        assertEquals(listOf(UmountPath("/system/etc/hosts", 2, persistent = true)), repository.state.value.paths)
    }

    @Test(timeout = 30_000)
    fun pathThatCannotBeSavedIsReportedAsFailed() {
        val repository = repository(saveFails = true)

        val result = runBlocking { repository.add("/system/etc/hosts", 2) }

        assertTrue(result.isFailure)
        assertFalse(saved.exists())
        assertTrue(repository.state.value.paths.none { it.persistent })
    }

    // a path reported as failed must not come into use at the next start
    @Test(timeout = 30_000)
    fun pathRefusedByTheKernelIsNotSaved() {
        val repository = repository(kernelRefuses = true)

        val result = runBlocking { repository.add("/system/etc/hosts", 2) }

        assertTrue(result.isFailure)
        assertFalse("saved: ${saved.takeIf { it.exists() }?.readText()}", saved.exists())
    }

    // the page can only tell the user about lists that ksud could not read if they do not look like empty ones
    @Test(timeout = 30_000)
    fun listsThatCannotBeReadAreNotEmptyLists() {
        val empty = repository().let { runBlocking { it.refresh() }.isSuccess to it.state.value }
        val unreadable = repository(listFails = true).let { runBlocking { it.refresh() }.isSuccess to it.state.value }

        assertTrue(empty.first)
        assertNotEquals(empty, unreadable)
    }
}
