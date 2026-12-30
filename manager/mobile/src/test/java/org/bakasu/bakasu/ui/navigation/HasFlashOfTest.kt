package org.bakasu.bakasu.ui.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HasFlashOfTest {
    private val zip = "file:///data/user/0/org.bakasu.bakasu/files/registry/module.zip"

    // the module update screen already runs this install: the notification's install must not start it again
    @Test
    fun runningUpdateOfTheSameZipIsFound() {
        assertTrue(listOf(Route.Main, Route.Flash.moduleUpdate(zip)).hasFlashOf(listOf(zip)))
    }

    @Test
    fun otherZipOrNoFlashIsNotFound() {
        assertFalse(listOf(Route.Main, Route.Flash.moduleUpdate("file:///other.zip")).hasFlashOf(listOf(zip)))
        assertFalse(listOf<Route>(Route.Main).hasFlashOf(listOf(zip)))
    }

    // several zips are installed in one go: a second request for any of them must not start it again
    @Test
    fun everyZipOfABatchIsFound() {
        val batch = listOf("file:///first.zip", "file:///middle.zip", "file:///last.zip")
        val backStack = listOf(Route.Main, Route.Flash.modules(batch))

        batch.forEach { assertTrue(it, backStack.hasFlashOf(listOf(it))) }
        assertFalse(backStack.hasFlashOf(listOf(zip)))
    }
}
