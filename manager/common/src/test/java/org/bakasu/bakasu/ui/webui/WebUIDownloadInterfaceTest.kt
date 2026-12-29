package org.bakasu.bakasu.ui.webui

import android.content.Context
import android.content.ContextWrapper
import android.util.Base64
import android.util.Log
import android.webkit.WebView
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WebUIDownloadInterfaceTest {
    private val storage: File = Files.createTempDirectory("webui-download-test").toFile()

    @After
    fun tearDown() {
        storage.deleteRecursively()
        System.clearProperty("test.external.storage")
    }

    @Suppress("UNCHECKED_CAST")
    private fun blobSessions(download: WebUIDownloadInterface) = WebUIDownloadInterface::class.java
        .getDeclaredField("blobSessions")
        .apply { isAccessible = true }
        .get(download) as MutableSet<String>

    // closing one WebUI cancels only the chunked downloads that WebUI started
    @Test
    fun destroyCancelsOnlyItsOwnBlobSessions() {
        val first = WebUIDownloadInterface(WebUIState())
        val second = WebUIDownloadInterface(WebUIState())
        val firstUrl = BlobDownloadHandler.registerBlobDownload("one.bin", null, storage).also { blobSessions(first).add(it) }
        val secondUrl = BlobDownloadHandler.registerBlobDownload("two.bin", null, storage).also { blobSessions(second).add(it) }

        second.destroy()

        assertFalse(BlobDownloadHandler.writeChunk(secondUrl, Base64.encodeToString(byteArrayOf(1), Base64.NO_WRAP)))
        assertTrue(BlobDownloadHandler.writeChunk(firstUrl, Base64.encodeToString(byteArrayOf(1), Base64.NO_WRAP)))
        first.destroy()
    }

    // a save that fails while writing leaves no partial file in Downloads (Android 8-9 path)
    @Test
    fun failedWriteRemovesThePartialFile() {
        System.setProperty("test.external.storage", storage.path)
        val publish = WebUIDownloadInterface::class.java.declaredMethods.single { it.name == "publishToDownloads" }
            .apply { isAccessible = true }
        val failing = object : InputStream() {
            private var left = 64 * 1024

            override fun read(): Int = if (left-- > 0) 1 else throw IOException("read failed")
        }
        val open: () -> InputStream = { failing }
        val onBytesWritten: (Long) -> Unit = {}

        try {
            val download = WebUIDownloadInterface(WebUIState())
            publish.invoke(download, null as Context?, "partial.bin", "application/octet-stream", open, onBytesWritten)
            fail("publishToDownloads returned after a failed write")
        } catch (e: InvocationTargetException) {
            assertTrue(e.cause is IOException)
        }

        val downloads = File(storage, "Download")
        assertEquals(emptyList<String>(), downloads.list()?.toList().orEmpty())
    }

    // a URL that no app opens is logged without its user info and query (the android.jar stub WebView
    // has no context, so startActivity fails and openExternal logs the URL)
    @Test
    fun openExternalFailureLogsTheUrlWithoutCredentials() {
        val secret = "fixture-secret-" + 7
        val state = WebUIState().apply { webView = WebView(ContextWrapper(null)) }
        Log.messages.clear()

        // telling the user needs a context, which the stub does not have: only the log line counts here
        runCatching { WebUIDownloadInterface(state).openExternal("https://user:$secret@example.com/path?token=$secret") }

        assertEquals(
            listOf("WebUIDownload: Failed to open https://example.com/path"),
            Log.messages.filter { it.startsWith("WebUIDownload: ") },
        )
    }
}
