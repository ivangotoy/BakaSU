package org.bakasu.bakasu.ui.webui

import org.junit.Assert.assertEquals
import org.junit.Test

class ChunkedDownloadMimeTypeTest {
    // download.js sends application/octet-stream for an untyped blob: the file name decides the type
    @Test
    fun genericTypeFallsBackToTheFileName() {
        assertEquals("image/png", chunkedDownloadMimeType("application/octet-stream", "shot.png"))
    }

    @Test
    fun specificTypeIsKept() {
        assertEquals("text/plain", chunkedDownloadMimeType("text/plain", "shot.png"))
    }
}
