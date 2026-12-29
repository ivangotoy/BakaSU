package org.bakasu.bakasu.ui.webui

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.bakasu.bakasu.data.AppSettingsRepository
import org.bakasu.bakasu.data.webui.WebUiBackend
import org.bakasu.bakasu.domain.model.WebUiCommandResult
import org.bakasu.bakasu.domain.model.WebUiProcess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebUiFilePickerTest {
    private val backup = Uri.parse("content://documents/backup.json")
    private val receivedFiles = mutableListOf<List<Uri>?>()

    private val activity = object : Activity() {
        override fun getApplicationContext(): Context = this
    }

    private val backend = object : WebUiBackend {
        override fun execute(command: String): WebUiCommandResult = error("not used")

        override fun spawn(command: String): WebUiProcess = error("not used")

        override fun listModules() = "[]"

        override fun openFile(path: String): InputStream? = null

        override fun listPackages(type: String) = "[]"

        override fun getPackagesInfo(packageNamesJson: String) = "[]"

        override fun iconPng(packageName: String, size: Int): ByteArray? = null
    }

    private inner class Page : WebView(activity) {
        lateinit var chrome: WebChromeClient

        override fun getSettings() = WebSettings()

        override fun setWebChromeClient(client: WebChromeClient?) {
            chrome = client!!
        }

        fun askForAFile() {
            val callback = ValueCallback<Array<Uri>> { receivedFiles += it?.toList() }
            assertTrue(chrome.onShowFileChooser(this, callback, null))
        }
    }

    private val page = Page()
    private val state = WebUIState().apply { modDir = "/data/adb/modules/demo" }.also {
        val settings = AppSettingsRepository(activity, CoroutineScope(Job()).apply { cancel() })
        createWebView(activity, it, backend, settings, colorsCssProvider = { "" }, webViewFactory = { page })
    }

    @Test
    fun pickedFileReachesThePageOnce() {
        page.askForAFile()
        state.onFileChooserResult(arrayOf(backup))
        state.onFileChooserResult(null)

        assertEquals(listOf(listOf(backup)), receivedFiles)
    }

    @Test
    fun questionAfterThePickerGetsItsAnswer() {
        page.askForAFile()
        state.onFileChooserResult(null)
        val confirm = JsResult()
        page.chrome.onJsConfirm(page, null, "Restore?", confirm)
        state.onConfirmResult(false)

        assertEquals("cancel", confirm.answer)
    }

    // the page's JavaScript stands still until its question is answered
    @Test
    fun alertDuringThePickerCanStillBeAnswered() {
        page.askForAFile()
        val alert = JsResult()
        page.chrome.onJsAlert(page, null, "Backup finished", alert)
        state.onFileChooserResult(arrayOf(backup))
        state.onAlertResult()

        assertTrue("the page still waits", alert.answer != null)
        assertEquals(listOf(listOf(backup)), receivedFiles)
    }

    @Test
    fun promptDuringThePickerCanStillBeAnswered() {
        page.askForAFile()
        val prompt = JsPromptResult()
        page.chrome.onJsPrompt(page, null, "Name", "backup", prompt)
        state.onFileChooserResult(null)
        state.onPromptResult("mine")

        assertTrue("the page still waits", prompt.answer != null)
    }

    @Test
    fun errorDuringThePickerStays() {
        page.askForAFile()
        state.uiEvent = WebUIEvent.Error("the page has ended")
        state.onFileChooserResult(null)

        assertEquals(WebUIEvent.Error("the page has ended"), state.uiEvent)
    }
}
