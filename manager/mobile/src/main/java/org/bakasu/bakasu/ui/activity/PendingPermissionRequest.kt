package org.bakasu.bakasu.ui.activity

import java.util.concurrent.atomic.AtomicReference

/**
 * The callback of the permission request in flight. The system permission dialog outlives an activity
 * recreation and its result goes to the new container's launcher, so the callback is kept here (app
 * scope) and runs once, from whichever container gets the result.
 */
class PendingPermissionRequest {
    private val callback = AtomicReference<((Map<String, Boolean>) -> Unit)?>(null)

    // one request is in flight at a time: a new one replaces an unanswered one
    fun start(onResult: (Map<String, Boolean>) -> Unit) = callback.set(onResult)

    fun finish(result: Map<String, Boolean>) {
        callback.getAndSet(null)?.invoke(result)
    }
}
