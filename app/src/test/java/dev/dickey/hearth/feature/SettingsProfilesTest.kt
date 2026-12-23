package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.settings.SettingsLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Settings has a Profiles row: it counts them, and is left out on a server without profiles. */
class SettingsProfilesTest {
    @Test fun `the Profiles row counts them, and is absent without profiles`() {
        assertEquals("1 profile", SettingsLogic.profilesNote(true, 1))
        assertEquals("3 profiles", SettingsLogic.profilesNote(true, 3))
        assertNull(SettingsLogic.profilesNote(false, 0))
    }
}
