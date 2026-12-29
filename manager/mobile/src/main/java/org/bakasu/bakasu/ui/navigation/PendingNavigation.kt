package org.bakasu.bakasu.ui.navigation

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import top.yukonga.miuix.kmp.nav.core.NavKey

/**
 * Routes asked for by a download callback, which outlives the screen and activity that started the
 * download: the current NavContainer drains them, also after an activity recreation.
 */
class PendingNavigation {
    private val routes = MutableStateFlow<List<Route>>(emptyList())
    val pending: StateFlow<List<Route>> = routes.asStateFlow()

    private val inUse = MutableStateFlow(0)
    val windowsInUse: StateFlow<Int> = inUse.asStateFlow()

    /** Counts the caller's window as in use until it is cancelled. */
    suspend fun countWindowInUse() {
        inUse.update { it + 1 }
        try {
            awaitCancellation()
        } finally {
            inUse.update { it - 1 }
        }
    }

    fun post(route: Route) = routes.update { (it - route + route).takeLast(MAX_PENDING) }

    // a flash of a zip already on the back stack (the download notification's install) is not started again
    fun drain(backStack: List<NavKey>): List<Route> = routes.getAndUpdate { emptyList() }.fold(emptyList()) { taken, route ->
        if (route is Route.Flash && (backStack + taken).hasFlashOf(route.uris)) taken else taken + route
    }

    private companion object {
        // routes also wait while the app is hidden: more than the downloads one starts, only a bound
        const val MAX_PENDING = 64
    }
}
