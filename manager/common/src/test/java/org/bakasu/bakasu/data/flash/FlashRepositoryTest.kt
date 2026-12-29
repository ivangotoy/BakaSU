package org.bakasu.bakasu.data.flash

import android.app.Application
import android.content.ContentResolver
import android.content.pm.ApplicationInfo
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.bakasu.bakasu.data.file.ModuleFileRepository
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.FlashOperation
import org.bakasu.bakasu.domain.model.FlashOperationUpdate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class FlashRepositoryTest {
    private val dir: File = Files.createTempDirectory("flash-repository-test").toFile()
    private val opened = AtomicInteger()
    private val firstOpened = CountDownLatch(1)
    private val release = CountDownLatch(1)

    // The install opens the module zip first: opening blocks until the test releases it, so the run
    // stays in KsuCliRepository.flashModule like a running ksud, then fails before any shell is built.
    // Every open is one install run.
    private val application = object : Application() {
        override fun getContentResolver(): ContentResolver {
            opened.incrementAndGet()
            firstOpened.countDown()
            release.await()
            throw IllegalStateException("module zip is not readable")
        }

        override fun getCacheDir(): File = dir

        override fun getFilesDir(): File = dir

        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = dir.path }

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getString(id: Int) = "unknown error"
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repository = FlashRepository(
        application,
        scope,
        ModuleFileRepository(application),
        KsuCliRepository(application),
    )
    private val module = FlashOperation.Module("content://example.com/module.zip")
    private val kernelZip = "content://example.com/kernel.zip"
    private val otherKernelZip = "content://example.com/other-kernel.zip"

    // the kernel flash worker thread ends at once on the JVM (its first string resource is null here,
    // before any shell); wait until it ended and the session shows its last state
    private fun awaitKernelFlashEnded() {
        awaitNoWorker()
        while (!repository.kernelFlashSession.value.progress.isFlashing) Thread.sleep(10)
    }

    private fun awaitNoWorker() {
        while (Thread.getAllStackTraces().keys.any { it is HorizonKernelWorker && it.isAlive }) Thread.sleep(10)
    }

    @After
    fun tearDown() {
        release.countDown()
        scope.cancel()
        dir.deleteRecursively()
    }

    // a recreated Flash screen (or a second route for the same zip) executes the running install
    // again: it must join that run, not start a second install, and see the same output and result
    @Test(timeout = 30_000)
    fun executeOfARunningOperationJoinsIt() = runBlocking {
        val first = async(Dispatchers.IO) { repository.execute(module).toList() }
        assertTrue(firstOpened.await(10, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { repository.execute(module).toList() }
        withTimeoutOrNull(2_000) { while (opened.get() < 2) delay(10) }
        release.countDown()

        val firstUpdates = first.await()
        val secondUpdates = second.await()
        assertEquals(1, opened.get())
        assertEquals(firstUpdates, secondUpdates)
        assertTrue(firstUpdates.last() is FlashOperationUpdate.Completed)
    }

    // flashing the same zip to the same slot again (a retry after a failure) must flash, not show
    // the old run
    @Test(timeout = 30_000)
    fun kernelFlashOfTheSameZipRunsAgainAfterTheRunEnded() {
        repository.startKernelFlash(kernelZip, "_a")
        awaitKernelFlashEnded()
        val ended = repository.kernelFlashSession.value

        repository.startKernelFlash(kernelZip, "_a")

        assertNotSame(ended, repository.kernelFlashSession.value)
    }

    // holds a kernel flash in its first progress report, before it touches any file, until the test
    // releases it; what the test thread itself dispatches runs at once
    private inner class HoldingDispatcher : CoroutineDispatcher() {
        private val testThread = Thread.currentThread()
        private val queue = ArrayDeque<Runnable>()
        private var draining = false
        val held = CountDownLatch(1)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (Thread.currentThread() !== testThread) {
                held.countDown()
                release.await()
                block.run()
                return
            }
            queue.add(block)
            if (draining) return
            draining = true
            while (queue.isNotEmpty()) queue.removeFirst().run()
            draining = false
        }
    }

    // two installers must never write a kernel partition at once: while a flash runs, one of another
    // zip or slot does not start (how it is refused is not checked here). A flash that does start ends
    // at once with an exception on the JVM, see awaitKernelFlashEnded
    @Test(timeout = 30_000)
    fun anotherKernelFlashDoesNotStartWhileOneRuns() {
        awaitNoWorker()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            for ((zip, slot) in listOf(otherKernelZip to "_a", kernelZip to "_b")) {
                val dispatcher = HoldingDispatcher()
                val repository = FlashRepository(
                    application,
                    CoroutineScope(SupervisorJob() + dispatcher),
                    ModuleFileRepository(application),
                    KsuCliRepository(application),
                )
                repository.startKernelFlash(kernelZip, "_a")
                assumeTrue("the first flash is not held", dispatcher.held.await(5, TimeUnit.SECONDS))

                val secondEnded = CountDownLatch(1)
                Thread.setDefaultUncaughtExceptionHandler { _, _ -> secondEnded.countDown() }
                runCatching { repository.startKernelFlash(zip, slot) }

                assertFalse("$zip was flashed to $slot beside the running flash", secondEnded.await(2, TimeUnit.SECONDS))
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    // once a flash is over, whatever its end was, another zip and another slot are flashed
    @Test(timeout = 30_000)
    fun anotherKernelFlashStartsAfterTheRunEnded() {
        for ((zip, slot) in listOf(kernelZip to "_a", otherKernelZip to "_a", otherKernelZip to "_b")) {
            repository.startKernelFlash(zip, slot)
            awaitKernelFlashEnded()

            val session = repository.kernelFlashSession.value
            assertEquals(zip, session.requestUri)
            assertEquals(slot, session.selectedSlot)
            assertEquals("", session.progress.error)
        }
    }

    // the screen was recreated after the run ended unobserved: it gets that run's output and result,
    // and the install does not run again
    @Test(timeout = 30_000)
    fun reattachAfterTheRunFinishedReplaysIt() = runBlocking {
        release.countDown()
        val finished = repository.execute(module).toList()

        assertEquals(finished, repository.execute(module, reattach = true).toList())
        assertEquals(1, opened.get())
    }

    // after process death the saved screen state says "started" but no run is known: report an
    // unknown result instead of installing again
    @Test(timeout = 30_000)
    fun reattachWithoutAKnownRunFailsClosed() = runBlocking {
        assertEquals(
            listOf(FlashOperationUpdate.Completed(showReboot = false, code = -1)),
            repository.execute(module, reattach = true).toList(),
        )
        assertEquals(0, opened.get())
    }

    // a kernel flash screen recreated after its flash ended shows that run and does not flash again
    @Test(timeout = 30_000)
    fun reattachToAnEndedKernelFlashDoesNotFlashAgain() {
        repository.startKernelFlash(kernelZip, "_a")
        awaitKernelFlashEnded()
        val ended = repository.kernelFlashSession.value

        repository.startKernelFlash(kernelZip, "_a", reattach = true)

        assertSame(ended, repository.kernelFlashSession.value)
    }

    // after process death the restored screen must not start a kernel flash by itself
    @Test(timeout = 30_000)
    fun reattachWithoutAKnownKernelFlashFailsClosed() {
        repository.startKernelFlash(kernelZip, "_a", reattach = true)

        val session = repository.kernelFlashSession.value
        assertEquals("unknown error", session.progress.error)
        assertFalse(session.progress.isFlashing)
        assertFalse(Thread.getAllStackTraces().keys.any { it is HorizonKernelWorker })
    }

    // a new start of an operation that already finished runs it again
    @Test(timeout = 30_000)
    fun executeAfterTheRunFinishedRunsAgain() = runBlocking {
        release.countDown()
        repository.execute(module).toList()
        repository.execute(module).toList()

        assertEquals(2, opened.get())
    }

    // the last line ksud prints is often the reason of a failure: every line of both streams reaches the
    // screen and the saved log before the result, also while the main thread draws and ksud already ended
    @Test(timeout = 30_000)
    fun lastLinesOfKsudAreKeptWhileTheMainThreadIsBusy() = runBlocking {
        val ended = File(dir, "ended")
        File(dir, System.mapLibraryName("ksud")).apply {
            writeText(
                $$"""
                #!/bin/sh
                [ "$1" = debug ] && exec sh
                echo "- Restoring boot"
                echo
                echo "Warning: slow storage" >&2
                echo "- Writing"
                echo "Error: No space left on device" >&2
                echo > "${0%/*}/ended"
                exit 3
                """.trimIndent() + "\n",
            )
            setExecutable(true)
        }
        val mainThreadBusy = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { mainThreadBusy.await() }

        val run = async(Dispatchers.IO) { repository.execute(FlashOperation.Restore).toList() }
        try {
            while (!ended.exists()) delay(10.milliseconds)
            withTimeoutOrNull(1.seconds) { run.join() }
        } finally {
            mainThreadBusy.countDown()
        }

        val updates = run.await()
        assertEquals(
            listOf("- Restoring boot", "", "- Writing"),
            updates.filterIsInstance<FlashOperationUpdate.Output>().map { it.line },
        )
        assertEquals(
            listOf("Warning: slow storage", "Error: No space left on device"),
            updates.filterIsInstance<FlashOperationUpdate.ErrorOutput>().map { it.line },
        )
        assertEquals(FlashOperationUpdate.Completed(showReboot = false, code = 3), updates.last())
    }
}
