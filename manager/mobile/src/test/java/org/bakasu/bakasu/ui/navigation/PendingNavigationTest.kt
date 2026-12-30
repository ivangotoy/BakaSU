package org.bakasu.bakasu.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test
import top.yukonga.miuix.kmp.nav.core.NavKey

class PendingNavigationTest {
    private val zip = "content://example.com/module.zip"

    // the update download completes after an activity recreation: its callback was built by the old
    // container, the route must still reach the current one, once
    @Test
    fun routeOfACompletedDownloadReachesTheCurrentContainer() {
        val pending = PendingNavigation()
        val onDownloaded: (String) -> Unit = { pending.post(Route.Flash.moduleUpdate(it)) }
        val current = mutableListOf<NavKey>(Route.Main)

        onDownloaded(zip)
        current += pending.drain(current)

        assertEquals(listOf(Route.Main, Route.Flash.moduleUpdate(zip)), current)
        assertEquals(emptyList<Route>(), pending.drain(current))
    }

    // the download notification's Install already started this zip (as a module install): the
    // update route must not install it a second time
    @Test
    fun aFlashOfAZipAlreadyOnTheStackIsNotStartedAgain() {
        val pending = PendingNavigation()
        pending.post(Route.Flash.moduleUpdate(zip))
        pending.post(Route.Flash.modules(listOf(zip)))

        assertEquals(emptyList<Route>(), pending.drain(listOf(Route.Main, Route.Flash.modules(listOf(zip)))))
    }

    @Test
    fun twoRoutesForTheSameZipStartOneFlash() {
        val pending = PendingNavigation()
        pending.post(Route.Flash.moduleUpdate(zip))
        pending.post(Route.Flash.modules(listOf(zip)))
        pending.post(Route.Flash.moduleUpdate(zip))

        assertEquals(1, pending.drain(listOf(Route.Main)).size)
    }

    // downloads that complete while no container drains: each one opens, in the order they completed
    @Test
    fun differentRoutesKeepTheirOrder() {
        val pending = PendingNavigation()
        val routes = listOf(
            Route.Flash.moduleUpdate(zip),
            Route.ScriptRun("content://example.com/script.sh"),
            Route.Flash.modules(listOf("content://example.com/other.zip")),
        )
        routes.forEach(pending::post)

        assertEquals(routes, pending.drain(listOf(Route.Main)))
    }

    // nothing drains while the app is hidden: every download completed until then still opens
    @Test
    fun manyDownloadsCompletedWhileHiddenAllOpen() {
        val pending = PendingNavigation()
        val routes = (1..20).map { Route.Flash.moduleUpdate("content://example.com/m$it.zip") }
        routes.forEach(pending::post)

        assertEquals(routes, pending.drain(listOf(Route.Main)))
    }

    // nothing drains while no activity exists: the pending routes stay bounded
    @Test
    fun undrainedRoutesAreBounded() {
        val pending = PendingNavigation()
        repeat(100) { pending.post(Route.Flash.moduleUpdate("content://example.com/m$it.zip")) }

        assertEquals((36 until 100).map { Route.Flash.moduleUpdate("content://example.com/m$it.zip") }, pending.drain(listOf(Route.Main)))
    }
}
