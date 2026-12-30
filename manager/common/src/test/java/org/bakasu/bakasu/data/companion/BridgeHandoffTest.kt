package org.bakasu.bakasu.data.companion

import org.bakasu.bakasu.domain.model.BridgeAction
import org.junit.Assert.assertEquals
import org.junit.Test

class BridgeHandoffTest {
    private fun assertHandoff(expected: Boolean, action: BridgeAction, vararg values: String) {
        for (value in values) assertEquals("$action '$value'", expected, isValidHandoff(action, value))
    }

    @Test
    fun webAddressesWithAHostAreHandedToTheOtherDevice() {
        assertHandoff(true, BridgeAction.LINK, "https://example.org", "http://example.org:8080/a%20b?c=d#e", "https://[::1]/")
    }

    // these stay on the device that shows the link
    @Test
    fun otherAddressesAreNotHandedOver() {
        assertHandoff(
            false,
            BridgeAction.LINK,
            "",
            "example.org",
            "https://",
            "https:///path",
            "mailto:me@example.org",
            "intent://a#Intent;scheme=https;end",
            "javascript:alert(1)",
            "file:///sdcard/a",
            "content://org.example/a",
        )
    }

    @Test
    fun aModuleIsHandedOverByItsIdAndNotByAPath() {
        assertHandoff(true, BridgeAction.WEBUI, "module", "my.module-2", "..module")
        assertHandoff(false, BridgeAction.WEBUI, "", " ", ".", "..", "../module", "a/b", "a\\b")
    }
}
