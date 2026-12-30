package org.bakasu.bakasu.ui.component.markdown

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test

class DocumentLinksTest {
    private val baseUrl = "https://raw.githubusercontent.com/owner/module/main/README.md"

    /** Follows [link] as a tap does. Returns the address given to the browser, "place: " with the text of the place, or null. */
    private fun follow(link: String, content: String = "", isMarkdown: Boolean = true): String? {
        var result: String? = null
        val browser = object : UriHandler {
            override fun openUri(uri: String) {
                result = uri
            }
        }
        val gray = Color.Gray
        val palette = DocumentPalette(TextStyle(fontSize = 14.sp, lineHeight = 20.sp), gray, gray, gray, gray, gray, false)
        val document = NativeDocument.parse(content, isMarkdown)
        lateinit var renderer: DocumentRenderer
        val recomposer = Recomposer(Dispatchers.Unconfined + BroadcastFrameClock())
        val composition = Composition(NoNodes(), recomposer)
        composition.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser, LocalDocumentPalette provides palette) {
                renderer = rememberDocumentRenderer(document, baseUrl) { destination ->
                    val heading = destination.element.closest("h1,h2,h3,h4,h5,h6")
                    result = "place: " + (heading ?: destination.element).text()
                }
            }
        }
        renderer.follow(link)
        composition.dispose()
        recomposer.cancel()
        return result
    }

    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit

        override fun insertBottomUp(index: Int, instance: Unit) = Unit

        override fun remove(index: Int, count: Int) = Unit

        override fun move(from: Int, to: Int, count: Int) = Unit

        override fun onClear() = Unit
    }

    // the anchors are the ones GitHub gives the headings of a README
    @Test
    fun linksReachTheHeadingsOfAMarkdownDocument() {
        val content = "# My module\n\n## Known issues\n\n## What's *new* in v1.2?\n\n## Fixes\n\n## Fixes (old)\n\n## Fixes\n"

        assertEquals("place: Known issues", follow("#known-issues", content))
        assertEquals("place: What's new in v1.2?", follow("#whats-new-in-v12", content))
        assertEquals("place: Fixes (old)", follow("#fixes-old", content))
        assertEquals("place: Fixes", follow("#fixes-1", content))
    }

    // these characters are common in addresses, but java.net.URI refuses them
    @Test
    fun linksWithPipesBracesOrABarePercentSignOpen() {
        for ((link, encoded) in listOf(
            "https://example.org/find?q=root|hide" to "https://example.org/find?q=root%7Chide",
            "https://example.org/new?body={text}" to "https://example.org/new?body=%7Btext%7D",
            "https://example.org/100%-free%20" to "https://example.org/100%25-free%20",
        )) {
            val opened = follow(link)
            // a browser opens both spellings
            assertEquals(link, encoded, if (opened == link) encoded else opened)
        }
    }

    @Test
    fun idsOfTheDocumentStayReachable() {
        val content = "<h2 id=\"user-content-install\">Install</h2><p id=\"s1\">First</p><p><a name=\"old\">Old</a></p>"

        assertEquals("place: Install", follow("#install", content, isMarkdown = false))
        assertEquals("place: First", follow("#s1", content, isMarkdown = false))
        assertEquals("place: Old", follow("#old", content, isMarkdown = false))
        assertEquals(null, follow("#nowhere", content, isMarkdown = false))
    }

    @Test
    fun encodedAddressesAreNotEncodedAgain() {
        for (link in listOf("https://example.org/a%20b%2Fc?d=%26e", "https://example.org/a%7Cb%25", "mailto:me@example.org")) {
            assertEquals(link, follow(link))
        }
    }

    @Test
    fun onlyWebAndMailAddressesWithoutUserInfoLeaveTheDocument() {
        for (link in listOf(
            "javascript:alert(1|2)",
            "file:///sdcard/a|b",
            "intent://a#Intent;S.b={c};end",
            "https://user@example.org/a|b",
            "https://example.org{@evil.example/",
        )) {
            assertEquals(link, null, follow(link))
        }
    }
}
