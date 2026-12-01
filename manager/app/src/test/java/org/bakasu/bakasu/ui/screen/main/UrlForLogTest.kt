package org.bakasu.bakasu.ui.screen.main

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlForLogTest {
    // the changelog URL comes from the module's update JSON: credentials in it must not reach logcat
    @Test
    fun userInfoQueryAndFragmentAreDropped() {
        val secret = "fixture-" + 7
        val url = "https://user:$secret@example.org:8443/raw/CHANGELOG.md?token=$secret#top"

        assertEquals("https://example.org:8443/raw/CHANGELOG.md", urlForLog(url))
    }

    @Test
    fun unparsableUrlIsNotLogged() {
        assertEquals("<unparsable url>", urlForLog("not a url"))
    }
}
