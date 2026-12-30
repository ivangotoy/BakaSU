package org.bakasu.bakasu.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UmountManagerUiActionTest {
    private val path = "/system/etc/hosts"

    @Test
    fun flagsOfUmountAreTakenAsTyped() {
        for (flags in listOf(0, 1, 2, 4, 8, 10)) {
            assertEquals(UmountManagerUiAction.Add(path, flags), UmountManagerUiAction.Add.fromInput(path, "$flags"))
        }
    }

    @Test
    fun blankPathIsRefused() {
        assertNull(UmountManagerUiAction.Add.fromInput("", "0"))
        assertNull(UmountManagerUiAction.Add.fromInput("  ", "2"))
    }

    // 0 is a choice of its own (normal unmount): what is not understood is refused or read right, never taken for 0
    @Test
    fun flagsThatAreNoPlainNumberAreNotTakenForZero() {
        for (typed in listOf("2 ", "0x2", "MNT_DETACH")) {
            val add = UmountManagerUiAction.Add.fromInput(path, typed)
            assertTrue("\"$typed\" became $add", add == null || add.flags == 2)
        }
        assertNull(UmountManagerUiAction.Add.fromInput(path, "4294967296"))
    }
}
