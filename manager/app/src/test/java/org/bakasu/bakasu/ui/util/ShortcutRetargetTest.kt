package org.bakasu.bakasu.ui.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutRetargetTest {
    // only shortcuts the system disabled after an icon switch come back; removed ones stay removed
    @Test
    fun onlyActivitySwitchDisabledShortcutsAreRevived() {
        assertTrue(disabledByActivitySwitch(enabled = false, disabledReason = 2))
        assertFalse(disabledByActivitySwitch(enabled = false, disabledReason = 1))
        assertFalse(disabledByActivitySwitch(enabled = false, disabledReason = 0))
        assertFalse(disabledByActivitySwitch(enabled = true, disabledReason = 0))
    }

    @Test
    fun onlyModuleShortcutsAreRetargeted() {
        assertTrue(isModuleShortcutId("module_action_foo"))
        assertTrue(isModuleShortcutId("module_webui_foo"))
        assertFalse(isModuleShortcutId("other_foo"))
    }
}
