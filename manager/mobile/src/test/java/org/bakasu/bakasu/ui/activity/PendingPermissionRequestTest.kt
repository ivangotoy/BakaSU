package org.bakasu.bakasu.ui.activity

import org.junit.Assert.assertEquals
import org.junit.Test

class PendingPermissionRequestTest {
    private val granted = mapOf("android.permission.POST_NOTIFICATIONS" to true)

    // the activity was recreated while the permission dialog was up: the result reaches the new
    // container, which must still start the download the user asked for, once
    @Test
    fun aResultAfterARecreationRunsTheRequestOnce() {
        val pending = PendingPermissionRequest()
        val results = mutableListOf<Map<String, Boolean>>()
        pending.start { results += it }

        pending.finish(granted)
        pending.finish(granted)

        assertEquals(listOf(granted), results)
    }

    // an unanswered request is replaced by the next one: nothing piles up and the old one never runs
    @Test
    fun aNewRequestReplacesAnUnansweredOne() {
        val pending = PendingPermissionRequest()
        val ran = mutableListOf<String>()
        pending.start { ran += "first" }
        pending.start { ran += "second" }

        pending.finish(granted)

        assertEquals(listOf("second"), ran)
    }

    // the system answers an interrupted request with an empty result: the request hears it as it is,
    // and does not run again with the answer of a later one
    @Test
    fun anInterruptedRequestIsAnsweredWithTheEmptyResult() {
        val pending = PendingPermissionRequest()
        val results = mutableListOf<Pair<String, Map<String, Boolean>>>()
        pending.start { results += "first" to it }

        pending.finish(emptyMap())
        pending.start { results += "second" to it }
        pending.finish(granted)

        assertEquals(listOf("first" to emptyMap(), "second" to granted), results)
    }
}
