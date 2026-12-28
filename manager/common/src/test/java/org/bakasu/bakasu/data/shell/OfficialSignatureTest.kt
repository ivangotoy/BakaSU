package org.bakasu.bakasu.data.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// isOfficialSignature reads both lines from ksud in a libsu root Shell: this drives its decision
class OfficialSignatureTest {
    private val forkRelease = "size: 0x2d5, hash: 572983b8a1be2134c6768f6505109ebe45f0796d78004a700c6d321c41e0efc8"
    private val bakaSuRelease = "size: 0x377, hash: d3469712b6214462764a1d8d3e5cbe1d6819a0b629791b9f4101867821f1df64"
    private val other = "size: 0x2df, hash: ${"ab".repeat(32)}"

    // the fork's release key is built into its kernels and kernelsu.ko (EXPECTED_*_IVANGOTOY), not a dynamic manager
    @Test
    fun forkReleaseKeyIsOfficialWithoutDynamicManager() {
        assertTrue(officialSignature(forkRelease) { null })
    }

    @Test
    fun bakaSuReleaseKeyIsOfficial() {
        assertTrue(officialSignature(bakaSuRelease) { error("dynamic manager not needed") })
    }

    @Test
    fun otherKeyIsOfficialOnlyAsTheRegisteredDynamicManager() {
        assertFalse(officialSignature(other) { null })
        assertFalse(officialSignature(other) { forkRelease })
        // ksud kernel dynamic-manager get prints the size in decimal
        assertTrue(officialSignature(other) { "size: 735, hash: ${"ab".repeat(32)}" })
    }

    @Test
    fun unreadableSignatureIsNotOfficial() {
        assertFalse(officialSignature(null) { forkRelease })
        assertFalse(officialSignature("Error: not an APK") { forkRelease })
    }
}
