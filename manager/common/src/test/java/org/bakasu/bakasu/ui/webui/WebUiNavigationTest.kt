package org.bakasu.bakasu.ui.webui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.AndroidRuntimeException
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.bakasu.bakasu.data.AppSettingsRepository
import org.bakasu.bakasu.data.webui.WebUiBackend
import org.bakasu.bakasu.domain.model.WebUiCommandResult
import org.bakasu.bakasu.domain.model.WebUiProcess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebUiNavigationTest {
    private var browserStarts = 0
    private val openedFiles = mutableListOf<String>()

    private val activity = object : Activity() {
        override fun getApplicationContext(): Context = this

        override fun startActivity(intent: Intent?) {
            browserStarts++
        }
    }

    private val backend = object : WebUiBackend {
        override fun execute(command: String): WebUiCommandResult = error("not used")

        override fun spawn(command: String): WebUiProcess = error("not used")

        override fun listModules() = "[]"

        override fun openFile(path: String): InputStream {
            openedFiles += path
            return "page".byteInputStream()
        }

        override fun listPackages(type: String) = "[]"

        override fun getPackagesInfo(packageNamesJson: String) = "[]"

        override fun iconPng(packageName: String, size: Int): ByteArray? = null
    }

    private inner class Page : WebView(activity) {
        lateinit var client: WebViewClient

        override fun getSettings() = WebSettings()

        override fun setWebViewClient(client: WebViewClient) {
            this.client = client
        }

        /**
         * Like the WebView: shouldOverrideUrlLoading is not called for POST requests or web pages in frames,
         * and a request without an answer is loaded. onPageStarted comes only after that, too late to stop it.
         */
        fun loadsFromTheNetwork(url: String, method: String = "GET", mainFrame: Boolean = true): Boolean {
            val request = request(url, method, mainFrame)
            if (method == "GET" && mainFrame && client.shouldOverrideUrlLoading(this, request)) return false
            return client.shouldInterceptRequest(this, request) == null
        }

        fun answer(url: String) = client.shouldInterceptRequest(this, request(url, "GET", true))

        private fun request(url: String, method: String, mainFrame: Boolean) = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)

            override fun isForMainFrame() = mainFrame

            override fun isRedirect() = false

            override fun hasGesture() = true

            override fun getMethod() = method

            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }
    }

    private fun modulePage(): Page {
        val page = Page()
        val settings = AppSettingsRepository(activity, CoroutineScope(Job()).apply { cancel() })
        val state = WebUIState().apply { modDir = "/data/adb/modules/demo" }
        createWebView(activity, state, backend, settings, colorsCssProvider = { "" }, webViewFactory = { page })
        return page
    }

    // the page that is shown has the ksu interface: a form must not put another site there
    @Test
    fun formPostToAnotherSiteDoesNotReplaceTheModulePage() {
        val page = modulePage()

        assertFalse(page.loadsFromTheNetwork("https://example.org/donate", method = "POST"))
        assertFalse(page.loadsFromTheNetwork("http://example.org/donate", method = "POST"))
        assertFalse(page.loadsFromTheNetwork("http://mui.kernelsu.org/index.html", method = "POST"))
    }

    @Test
    fun formPostToAPageOfTheModuleIsServedFromTheModule() {
        val page = modulePage()

        assertFalse(page.loadsFromTheNetwork("https://mui.kernelsu.org/saved.html", method = "POST"))

        assertEquals(listOf("/data/adb/modules/demo/webroot/saved.html"), openedFiles)
    }

    // every frame has the ksu interface: the WebView is told with each file of the module to show only the module's own frames
    @Test
    fun filesOfTheModuleForbidFramesOfOtherSites() {
        val page = modulePage()

        for (path in listOf("index.html", "sub/frame.html", "missing.html")) {
            val policy = page.answer("https://mui.kernelsu.org/$path")!!.responseHeaders["Content-Security-Policy"]
            assertEquals(path, "frame-src 'self' blob: data:; object-src 'self' blob: data:", policy)
        }
    }

    @Test
    fun resourcesOfOtherSitesLoad() {
        val page = modulePage()

        assertTrue(page.loadsFromTheNetwork("https://example.org/script.js", mainFrame = false))
        assertTrue(page.loadsFromTheNetwork("https://example.org/api", method = "POST", mainFrame = false))
    }

    @Test
    fun linkToAnotherSiteOpensInTheBrowser() {
        val page = modulePage()

        assertFalse(page.loadsFromTheNetwork("https://example.org/"))

        assertEquals(1, browserStarts)
    }

    // intent:, file: and content: addresses could reach apps and files of the phone: the browser is for web pages only
    @Test
    fun linksThatAreNotWebPagesAreBlocked() {
        val page = modulePage()

        for (url in listOf("intent://scan/#Intent;scheme=zxing;end", "file:///data/local/tmp/a.html", "content://media/1", "market://details?id=a")) {
            assertFalse(url, page.loadsFromTheNetwork(url))
        }

        assertEquals(0, browserStarts)
    }

    // the page of a watch module closes its session when the WebView is missing: it must see that there is no page
    @Test
    fun missingWebViewIsNeverReportedAsReady() {
        val settings = AppSettingsRepository(activity, CoroutineScope(Job()).apply { cancel() })
        val state = WebUIState().apply { modDir = "/data/adb/modules/demo" }

        val created = runCatching {
            createWebView(activity, state, backend, settings, colorsCssProvider = { "" }, webViewFactory = { throw AndroidRuntimeException("no WebView") })
        }

        assertTrue(created.isFailure || state.uiEvent is WebUIEvent.Error)
        assertNull(state.webView)
    }
}
