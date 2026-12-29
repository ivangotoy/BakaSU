package org.bakasu.bakasu.domain.model

import org.bakasu.bakasu.Natives.Profile.Namespace
import org.bakasu.bakasu.Natives.Profile.RootProfileFlag
import org.junit.Assert.assertEquals
import org.junit.Test

class AppProfileModeTest {
    private val profile = AppProfile(
        name = "com.example.app",
        currentUid = 10123,
        allowSu = true,
        nonRootUseDefault = false,
        umountModules = false,
    )
    private val template = ProfileTemplate(
        id = "shell",
        namespace = Namespace.INDIVIDUAL.ordinal,
        uid = 2000,
        gid = 2001,
        groups = listOf(1004, 3003),
        capabilities = listOf(1, 21),
        context = "u:r:shell:s0",
        rules = listOf("allow a b c d", "allow e f g h"),
    )

    // the kernel reads the flags of the profile only: a template that locks has to lock the app
    @Test
    fun templateTurnsNoNewPrivsOn() {
        val locking = template.copy(flags = listOf(RootProfileFlag.NO_NEW_PRIVS.ordinal))

        assertEquals(1L, profile.copy(flags = 0L).withTemplate(locking).flags)
    }

    @Test
    fun templateTurnsNoNewPrivsOff() {
        val permitting = template.copy(flags = emptyList())

        assertEquals(0L, profile.copy(flags = 1L).withTemplate(permitting).flags)
    }

    // what is not part of a template stays as the app had it
    @Test
    fun templateReplacesOnlyTheRootProfile() {
        assertEquals(
            profile.copy(
                rootUseDefault = false,
                rootTemplate = "shell",
                uid = 2000,
                gid = 2001,
                groups = listOf(1004, 3003),
                capabilities = listOf(1, 21),
                context = "u:r:shell:s0",
                namespace = Namespace.INDIVIDUAL.ordinal,
                rules = "allow a b c d\nallow e f g h",
            ),
            profile.withTemplate(template),
        )
    }

    @Test
    fun customModeKeepsTheValuesOfTheTemplate() {
        val chosen = profile.copy(flags = 0L).withTemplate(template.copy(flags = emptyList()))

        assertEquals(chosen.copy(rootTemplate = null), chosen.withMode(AppProfileMode.CUSTOM))
    }
}
