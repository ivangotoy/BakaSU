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

    // a toggle that the kernel applied but `ksud feature save` could not save is gone after a reboot:
    // it is reported as failed (made-up ksud: `debug su` is the root shell, `feature save` fails)
    @Test(timeout = 30_000)
    fun toggleIsReportedAsFailedWhenTheSaveFails() {
        File(libDir, System.mapLibraryName("ksud")).apply {
            writeText(
                """
                #!/bin/sh
                echo "${'$'}*" >> '${calls.path}'
                case "${'$'}1 ${'$'}2" in
                "debug su") exec sh ;;
                "feature save") exit 1 ;;
                esac
                exit 0
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val repository = KernelRepository(Application(), KsuCliRepository(context))

        val applied = runBlocking { repository.setShellSuAdbOnlyEnabled(true) }

        assertFalse(applied)
        assertEquals(
            listOf("debug su", "feature set shell_su_adb_only 1", "debug su", "feature save"),
            calls.readLines(),
        )
    }
}
