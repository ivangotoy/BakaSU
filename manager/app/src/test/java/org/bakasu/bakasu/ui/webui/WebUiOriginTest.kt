package org.bakasu.bakasu.ui.webui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebUiOriginTest {
    @Test
    fun webUiPagesAndTheirBlobUrlsStayInTheWebView() {
        assertTrue(isWebUiOrigin("https://mui.kernelsu.org/index.html"))
        assertTrue(isWebUiOrigin("blob:https://mui.kernelsu.org/2f7c3c1e-1b2a-4c5d-8e9f-0a1b2c3d4e5f"))
    }

    @Test
    fun otherOriginsAndSchemesAreNotTheWebUi() {
        assertFalse(isWebUiOrigin("https://example.org/"))
        assertFalse(isWebUiOrigin("http://mui.kernelsu.org/"))
        assertFalse(isWebUiOrigin("blob:https://example.org/2f7c3c1e"))
        assertFalse(isWebUiOrigin("file:///data/adb/modules"))
        assertFalse(isWebUiOrigin("intent://example.org#Intent;end"))
    }
}
