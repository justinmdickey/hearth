package dev.dickey.hearth.feature.profiles

import dev.dickey.hearth.model.Permissions
import dev.dickey.hearth.model.Profile
import dev.dickey.hearth.model.ShellMode
import dev.dickey.hearth.net.parseObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The per-profile switch "Ask before risky commands" (server field `askRisky`). */
class RiskyAsksLogicTest {
    private fun parse(json: String) = Profile.of(parseObject(json)!!)!!

    @Test fun `parsed from the server, null when an older server leaves it out`() {
        assertEquals(true, parse("""{"id":"h","name":"Homelab","askRisky":true}""").askRisky)
        assertEquals(false, parse("""{"id":"h","name":"Homelab","askRisky":false}""").askRisky)
        assertNull(parse("""{"id":"h","name":"Homelab"}""").askRisky)
    }

    @Test fun `row shows only when the server has it and the profile can use the shell or files`() {
        val p = Profile("h", "Homelab", askRisky = false)
        assertEquals(false, RiskyAsks.value(p))
        assertNull("older server: no row", RiskyAsks.value(p.copy(askRisky = null)))
        assertNull("no shell, no files: nothing to ask about", RiskyAsks.value(p.copy(permissions = Permissions(shell = ShellMode.Off, files = false))))
        assertEquals(false, RiskyAsks.value(p.copy(permissions = Permissions(shell = ShellMode.Off, files = true))))
    }
}
