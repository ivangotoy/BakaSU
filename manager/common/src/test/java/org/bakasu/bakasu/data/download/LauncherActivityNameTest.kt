package org.bakasu.bakasu.data.download

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherActivityNameTest {
    // the alternative icon disables MainActivity: a notification aimed at it could not be opened
    @Test
    fun disabledMainActivityTargetsTheAlias() {
        assertEquals(
            "org.bakasu.bakasu.ui.MainActivityAlias",
            launcherActivityName(PackageManager.COMPONENT_ENABLED_STATE_DISABLED),
        )
    }

    @Test
    fun defaultOrEnabledMainActivityIsTargeted() {
        assertEquals("org.bakasu.bakasu.ui.MainActivity", launcherActivityName(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT))
        assertEquals("org.bakasu.bakasu.ui.MainActivity", launcherActivityName(PackageManager.COMPONENT_ENABLED_STATE_ENABLED))
    }
}
