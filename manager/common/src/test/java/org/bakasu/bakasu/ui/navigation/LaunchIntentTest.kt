package org.bakasu.bakasu.ui.navigation

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.bakasu.bakasu.data.download.DownloadService
import org.bakasu.bakasu.ui.component.ZipFileDetector
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchIntentTest {
    private val dir: File = Files.createTempDirectory("launch-intent-test").toFile()
    private val cache = File(dir, "cache").apply { mkdirs() }

    private val context: Context = object : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {
            override fun openInputStream(uri: Uri): InputStream = File(uri.path!!).inputStream()
        }

        override fun getContentResolver(): ContentResolver = resolver

        override fun getCacheDir(): File = cache
    }

    private class TestIntent(
        private val action: String,
        private val data: Uri? = null,
        private val extras: Map<String, String> = emptyMap(),
    ) : Intent() {
        override fun getAction(): String = action

        override fun getData(): Uri? = data

        override fun getStringExtra(name: String?): String? = extras[name]
    }

    private val module = arrayOf("module.prop" to "id=own\nname=Own\n")
    private val kernel = arrayOf("anykernel.sh" to "kernel.string=Kernel\n", "tools/busybox" to "")

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun zip(vararg files: Pair<String, String>): Uri {
        val file = File(dir, "test.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            files.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return Uri.parse("file://${file.path}")
    }

    private fun resolve(intent: Intent) = runBlocking { resolveLaunchIntent(context, intent, "token", ZipFileDetector()) }

    private fun downloaded(module: Uri, token: String) = TestIntent(
        DownloadService.ACTION_INSTALL_MODULE,
        extras = mapOf(DownloadService.EXTRA_MODULE_URI to module.toString(), DownloadService.EXTRA_TOKEN to token),
    )

    @Test
    fun openedModuleIsInstalledOnlyAfterAQuestion() {
        val action = resolve(TestIntent(Intent.ACTION_VIEW, zip(*module))) as LaunchAction.InstallModules

        assertEquals(listOf("Own"), action.zipFileInfos.map { it.name })
        assertTrue(action.requiresConfirmation)
    }

    @Test
    fun openedKernelZipIsAKernelInstall() {
        val action = resolve(TestIntent(Intent.ACTION_VIEW, zip(*kernel))) as LaunchAction.InstallKernel

        assertEquals("Kernel", action.zipFileInfo.name)
    }

    @Test
    fun startFromTheLauncherInstallsNothing() {
        assertNull(resolve(TestIntent(Intent.ACTION_MAIN)))
    }

    // any app can send this intent: only the token of the own notification makes it an install without a question
    @Test
    fun downloadedModuleIsInstalledWithoutAQuestionOnlyWithTheToken() {
        val module = zip(*module)
        val action = resolve(downloaded(module, "token")) as LaunchAction.InstallModules

        assertEquals(listOf("Own"), action.zipFileInfos.map { it.name })
        assertFalse(action.requiresConfirmation)
        for (token in listOf("other", "toke", " ", "")) assertNull(resolve(downloaded(module, token)))
    }
}
