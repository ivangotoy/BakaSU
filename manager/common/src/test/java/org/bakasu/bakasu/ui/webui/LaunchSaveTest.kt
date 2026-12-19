package org.bakasu.bakasu.ui.webui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchSaveTest {
    // a save cancelled before it started (the WebUI closed first) clears its progress and still drops its spool
    @Test
    fun saveCancelledBeforeItStartsReportsNotStarted() {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined).apply { cancel() }
        val calls = mutableListOf<String>()

        scope.launchSave(onNotStarted = { calls += "notStarted" }, onDone = { calls += "done" }) { calls += "save" }

        assertEquals(listOf("notStarted", "done"), calls)
    }

    // a save that runs posts its own result: only onDone follows it
    @Test
    fun saveThatRunsOnlyCallsOnDone() {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val calls = mutableListOf<String>()

        scope.launchSave(onNotStarted = { calls += "notStarted" }, onDone = { calls += "done" }) { calls += "save" }

        assertEquals(listOf("save", "done"), calls)
    }
}
