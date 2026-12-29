package org.bakasu.bakasu.data.module

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.ModuleActionUpdate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class ModuleActionRepositoryTest {
    private val dir: File = Files.createTempDirectory("module-action-test").toFile()

    private val context = object : ContextWrapper(null) {
        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = dir.path }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    // an action that gives up says why in its last lines: they come before the result, marked by stream,
    // also while the main thread draws and the action already ended
    @Test(timeout = 30_000)
    fun lastLinesOfAnActionAreKeptWhileTheMainThreadIsBusy() = runBlocking {
        val ended = File(dir, "ended")
        File(dir, System.mapLibraryName("ksud")).apply {
            writeText(
                $$"""
                #!/bin/sh
                [ "$1" = debug ] && exec sh
                echo "action of $3"
                echo "! No network"
                echo "exit 1" >&2
                echo > "${0%/*}/ended"
                exit 1
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val mainThreadBusy = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { mainThreadBusy.await() }

        val run = async(Dispatchers.IO) {
            ModuleActionRepository(KsuCliRepository(context)).execute("some.module").toList()
        }
        try {
            while (!ended.exists()) delay(10.milliseconds)
            withTimeoutOrNull(1.seconds) { run.join() }
        } finally {
            mainThreadBusy.countDown()
        }

        val updates = run.await()
        val (errors, lines) = updates.filterIsInstance<ModuleActionUpdate.Output>().partition { it.isError }
        assertEquals(listOf("action of some.module", "! No network"), lines.map { it.text })
        assertEquals(listOf("exit 1"), errors.map { it.text })
        assertEquals(ModuleActionUpdate.Completed(successful = false), updates.last())
    }
}
