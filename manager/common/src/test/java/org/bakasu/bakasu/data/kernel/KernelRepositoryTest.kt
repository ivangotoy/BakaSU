package org.bakasu.bakasu.data.kernel

import android.app.Application
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelRepositoryTest {
    private val libDir: File = Files.createTempDirectory("kernel-repository-test").toFile()
    private val calls = File(libDir, "calls")

    private val context = object : ContextWrapper(null) {
        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = libDir.path }
    }

    @After
    fun tearDown() {
        libDir.deleteRecursively()
    }

    // made-up ksud: `debug su` is the root shell, the other commands are logged and end with the given exit codes
    private fun ksud(setExit: Int = 0, saveExit: Int = 0) {
        File(libDir, System.mapLibraryName("ksud")).apply {
            writeText(
                """
                #!/bin/sh
                echo "${'$'}*" >> '${calls.path}'
                case "${'$'}1 ${'$'}2" in
                "debug su") exec sh ;;
                "feature set") exit $setExit ;;
                "feature save") exit $saveExit ;;
                esac
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
    }

    // a toggle that the kernel applied but `ksud feature save` could not save is gone after a reboot:
    // it is reported as failed
    @Test(timeout = 30_000)
    fun toggleIsReportedAsFailedWhenTheSaveFails() {
        ksud(saveExit = 1)
        val repository = KernelRepository(Application(), KsuCliRepository(context))

        val applied = runBlocking { repository.setShellSuAdbOnlyEnabled(true) }

        assertFalse(applied)
        assertEquals(
            listOf("debug su", "feature set shell_su_adb_only 1", "debug su", "feature save"),
            calls.readLines(),
        )
    }

    @Test(timeout = 30_000)
    fun toggleIsReportedAsAppliedWhenItIsSaved() {
        ksud()
        val repository = KernelRepository(Application(), KsuCliRepository(context))

        val applied = runBlocking { repository.setShellSuAdbOnlyEnabled(false) }

        assertTrue(applied)
        assertEquals(
            listOf("feature set shell_su_adb_only 0", "feature save"),
            calls.readLines().filter { it.startsWith("feature") },
        )
    }

    // a toggle that ksud refuses, for example because a module manages the feature, changed nothing: nothing is saved
    @Test(timeout = 30_000)
    fun refusedToggleIsReportedAsFailedAndNotSaved() {
        ksud(setExit = 1)
        val repository = KernelRepository(Application(), KsuCliRepository(context))

        val applied = runBlocking { repository.setShellSuAdbOnlyEnabled(true) }

        assertFalse(applied)
        assertEquals(
            listOf("feature set shell_su_adb_only 1"),
            calls.readLines().filter { it.startsWith("feature") },
        )
    }
}
