package org.bakasu.bakasu.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class NavigatorTest {
    private val editor = Route.TemplateEditor("my.template", readOnly = false)

    // the template editor closes with a result: only the editor goes, and the list below hears it once
    @Test
    fun aResultClosesOnePageAndReachesThePageBelowOnce() {
        val navigator = Navigator(Route.Main, Route.AppProfileTemplate)
        navigator.navigateForResult(editor, "template_edit")
        assertEquals(listOf(Route.Main, Route.AppProfileTemplate, editor), navigator.backStack.toList())

        navigator.setResult("template_edit", true)

        assertEquals(listOf(Route.Main, Route.AppProfileTemplate), navigator.backStack.toList())
        assertEquals(listOf(true), navigator.observeResult<Boolean>("template_edit").replayCache)
        navigator.clearResult("template_edit")
        assertEquals(emptyList<Boolean>(), navigator.observeResult<Boolean>("template_edit").replayCache)
    }

    @Test
    fun theFirstPageIsNeverClosed() {
        val navigator = Navigator(Route.Main)

        navigator.setResult("template_edit", true)

        assertEquals(listOf(Route.Main), navigator.backStack.toList())
    }

    // back is pressed while the page is about to close by itself: the page below stays open
    @Test
    fun twoClosesInTheSameMomentCloseOnePage() {
        val navigator = Navigator(Route.Main, Route.AppProfileTemplate, editor)

        navigator.pop()
        navigator.pop()

        assertEquals(listOf(Route.Main, Route.AppProfileTemplate), navigator.backStack.toList())
    }

    // the display cannot hold two equal pages
    @Test
    fun thePageOnTopIsNotOpenedTwice() {
        val navigator = Navigator(Route.Main)

        navigator.push(Route.AppProfileTemplate)
        navigator.push(Route.AppProfileTemplate)

        assertEquals(listOf(Route.Main, Route.AppProfileTemplate), navigator.backStack.toList())
    }
}
