package org.bakasu.bakasu.ui.webui

import android.net.Uri
import android.util.Base64
import android.webkit.WebResourceRequest
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlobDownloadHandlerTest {
    private val cacheDir: File = Files.createTempDirectory("blob-test").toFile()

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    private fun request(url: String) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)

        override fun isForMainFrame() = false

        override fun isRedirect() = false

        override fun hasGesture() = false

        override fun getMethod() = "GET"

        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    // the page gets the session URL back and passes it to writeChunk / completeDownload
    @Test
    fun chunksAreAcceptedUnderTheReturnedUrl() {
        val url = BlobDownloadHandler.registerBlobDownload("a.bin", "application/octet-stream", cacheDir)
        val first = byteArrayOf(1, 2, 3)
        val second = byteArrayOf(4, 5)

        assertTrue(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(first, Base64.NO_WRAP)))
        assertTrue(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(second, Base64.NO_WRAP)))
        val done = BlobDownloadHandler.completeDownload(url)

        assertNotNull(done)
        assertEquals("a.bin", done!!.fileName)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), done.file.readBytes())
        BlobDownloadHandler.cancelDownload(url)
        assertFalse(done.file.exists())
    }

    // cancelling by URL removes the spool file
    @Test
    fun cancelByUrlDeletesTheSpoolFile() {
        val url = BlobDownloadHandler.registerBlobDownload("b.bin", null, cacheDir)
        assertTrue(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(9), Base64.NO_WRAP)))

        BlobDownloadHandler.cancelDownload(url)

        assertEquals(0, cacheDir.listFiles()!!.size)
        assertFalse(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(9), Base64.NO_WRAP)))
    }

    // a chunk that cannot be written ends the session: no spool file stays and it cannot be completed
    @Test
    fun failedChunkEndsTheSession() {
        val url = BlobDownloadHandler.registerBlobDownload("c.bin", null, cacheDir)
        assertTrue(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(1), Base64.NO_WRAP)))

        assertFalse(BlobDownloadHandler.writeChunk(url, "A"))

        assertEquals(0, cacheDir.listFiles()!!.size)
        assertFalse(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(2), Base64.NO_WRAP)))
        assertNull(BlobDownloadHandler.completeDownload(url))
    }

    // the finished file is being published: a late chunk or a second end must not touch it
    @Test
    fun lateCallsLeaveAFinishedDownloadAlone() {
        val url = BlobDownloadHandler.registerBlobDownload("d.bin", null, cacheDir)
        assertTrue(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(1, 2), Base64.NO_WRAP)))
        val done = BlobDownloadHandler.completeDownload(url)!!

        assertFalse(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(3), Base64.NO_WRAP)))
        assertNull(BlobDownloadHandler.completeDownload(url))

        assertArrayEquals(byteArrayOf(1, 2), done.file.readBytes())
        BlobDownloadHandler.cancelDownload(url)
    }

    // the stale sweep keeps a session that is still being written, however old it is
    @Test
    fun staleSweepKeepsADownloadThatIsStillWritten() {
        val url = BlobDownloadHandler.registerBlobDownload("long.bin", null, cacheDir)
        val pending = BlobDownloadHandler::class.java.getDeclaredField("pendingDownloads")
            .apply { isAccessible = true }
            .get(BlobDownloadHandler) as Map<*, *>
        val session = pending[url.substringAfterLast('/')]!!
        session.javaClass.getDeclaredField("lastWrite").apply { isAccessible = true }
            .setLong(session, System.currentTimeMillis() - 10 * 60 * 1000L)
        assertTrue(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(1), Base64.NO_WRAP)))

        BlobDownloadHandler::class.java.getDeclaredMethod("cleanupStaleDownloads")
            .apply { isAccessible = true }
            .invoke(BlobDownloadHandler)

        assertTrue(BlobDownloadHandler.writeChunk(url, Base64.encodeToString(byteArrayOf(2), Base64.NO_WRAP)))
        BlobDownloadHandler.cancelDownload(url)
    }

    // a blob URL without a path is answered with an error response, not an exception
    @Test
    fun blobUrlWithoutPathIsRefusedWithoutThrowing() {
        val response = BlobDownloadHandler.shouldInterceptRequest(request("https://blob-download.kernelsu.internal"))

        assertNotNull(response)
    }
}
