package org.bakasu.bakasu.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.bakasu.bakasu.domain.model.ProxyConfig
import org.bakasu.bakasu.domain.model.ProxyType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsRepositoryTest {
    private val dir: File = Files.createTempDirectory("app-settings-repository-test").toFile()
    private val folder = File(dir, "datastore")
    private val file = File(folder, "app_preferences.preferences_pb")
    private var job = SupervisorJob()

    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir

        // no preference files of older versions
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getAll" -> emptyMap<String, Any>()
                "contains" -> false
                else -> null
            }
        } as SharedPreferences
    }

    private val oldProxy = ProxyConfig(ProxyType.HTTP, "old.example", 8080)
    private val newProxy = ProxyConfig(ProxyType.SOCKS5, "new.example", 1080)

    @After
    fun tearDown() {
        runBlocking { job.cancelAndJoin() }
        dir.deleteRecursively()
    }

    // a new process of the app: only the files are left of the one before
    private suspend fun start(): AppSettingsRepository {
        job.cancelAndJoin()
        job = SupervisorJob()
        return AppSettingsRepository(context, CoroutineScope(job + Dispatchers.Default)).also { it.preload() }
    }

    private suspend fun isStored(text: String): Boolean = withTimeoutOrNull(3_000) {
        while (!file.isFile || text !in file.readText(Charsets.ISO_8859_1)) delay(10)
        true
    } ?: false

    // nothing can be written while a file stands in the place of the folder, not even by root
    private suspend fun withFullStorage(block: suspend () -> Unit) {
        val kept = File(dir, "kept")
        folder.mkdirs()
        assertTrue(folder.renameTo(kept) && folder.createNewFile())
        block()
        assertTrue(folder.delete() && kept.renameTo(folder))
    }

    @Test(timeout = 30_000)
    fun changedSettingsAreThereAfterARestart() = runBlocking {
        val settings = start()
        settings.saveProxy(newProxy)
        settings.theme.update { it.copy(mode = "dark") }
        assertTrue(isStored("dark"))

        val restarted = start()

        assertEquals(newProxy, restarted.proxy)
        assertEquals("dark", restarted.theme.value.mode)
    }

    // "Could not save proxy settings. Your previous settings are still in use."
    @Test(timeout = 30_000)
    fun proxyThatCannotBeStoredIsNotUsed() = runBlocking {
        val settings = start()
        settings.saveProxy(oldProxy)
        assertTrue(isStored("old.example"))

        withFullStorage { runCatching { settings.saveProxy(newProxy) } }

        assertEquals(oldProxy, settings.proxy)
    }

    @Test(timeout = 30_000)
    fun changeThatCannotBeStoredDoesNotStopLaterOnes() = runBlocking {
        val settings = start()
        settings.saveProxy(oldProxy)
        assertTrue(isStored("old.example"))
        withFullStorage {
            settings.theme.update { it.copy(mode = "dark") }
            delay(500)
        }

        settings.platform.update { it.copy(dpi = 480) }
        assertTrue(isStored("480"))

        val restarted = start()
        assertEquals(480, restarted.platform.value.dpi)
        assertEquals(oldProxy, restarted.proxy)
    }

    // zero bytes are what a power cut can leave behind
    @Test(timeout = 30_000)
    fun settingsAreStoredAgainAfterTheFileWasDamaged() = runBlocking {
        start().saveProxy(oldProxy)
        assertTrue(isStored("old.example"))
        job.cancelAndJoin()
        file.writeBytes(ByteArray(file.length().toInt()))

        val settings = start()
        assertEquals(ProxyConfig(), settings.proxy)
        settings.saveProxy(newProxy)
        isStored("new.example")

        assertEquals(newProxy, start().proxy)
    }
}
