package org.bakasu.bakasu.data.module

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.bakasu.bakasu.data.shell.KsuCliRepository
import org.bakasu.bakasu.domain.model.ModuleActionUpdate
import org.bakasu.bakasu.domain.model.ModuleActionUpdate.Completed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class ModuleActionRepositoryTest {
    private val dir: File = Files.createTempDirectory("module-action-test").toFile()
    private val runs = File(dir, "runs")
    private val context = object : ContextWrapper(null) {
        override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = dir.path }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repository: ModuleActionRepository = koinApplication {
        modules(
            module {
                single<Context> { context }
                single { scope }
                singleOf(::KsuCliRepository)
                singleOf(::ModuleActionRepository)
            },
        )
    }.koin.get()

    // a shell script takes the place of ksud: "debug su" is the root shell, "module action" notes each
    // argument on a line of its own and ends with the given status
    private fun ksud(status: Int) {
        File(dir, System.mapLibraryName("ksud")).apply {
            writeText(
                "#!/bin/sh\n[ \"$1\" = debug ] && exec sh\n" +
                    "for word; do echo \"\$word\"; done >> '${runs.path}'\nexit $status\n",
            )
            setExecutable(true)
        }
    }

    private fun run(id: String) = runBlocking { repository.execute(id).toList() }

    @After
    fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test(timeout = 30_000)
    fun theExitStatusDecidesAboutSuccess() {
        ksud(0)
        assertEquals(listOf(Completed(true)), run("module"))
        ksud(1)
        assertEquals(listOf(Completed(false)), run("module"))
    }

    // the root shell must not read a part of the id as a command
    @Test(timeout = 30_000)
    fun theModuleIdIsOneWordForTheShell() {
        ksud(0)
        val id = "it's; echo a $(echo b)"
        run(id)
        assertEquals(listOf("module", "action", id), runs.readLines())
    }

    @Test(timeout = 30_000)
    fun anActionThatEndedRunsAgain() {
        ksud(1)
        repeat(3) { run("module") }
        assertEquals(List(3) { listOf("module", "action", "module") }.flatten(), runs.readLines())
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
            repository.execute("some.module").toList()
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
