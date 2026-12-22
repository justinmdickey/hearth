package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.SlashCommands
import dev.dickey.hearth.feature.chat.SlashTap
import dev.dickey.hearth.model.ClaudeParse
import dev.dickey.hearth.model.CommandEntry
import dev.dickey.hearth.net.parseObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 1.15: the slash command catalogue: parsing, what is hidden, arguments, the popup order, taps and Send. Fake data only. */
class Release115SlashTest {
    companion object {
        fun fixture(name: String): String = (File("../docs/fixtures/$name").takeIf { it.exists() } ?: File("docs/fixtures/$name")).readText()
        val catalogue by lazy { ClaudeParse.catalogue(parseObject(fixture("commands-claude.json"))!!) }
        val usable by lazy { SlashCommands.usable(catalogue.commands) }
    }

    private fun names(l: List<CommandEntry>) = l.map { it.name }

    @Test fun `the catalogue parses and hides what the app can't run`() {
        assertEquals("claude-code", catalogue.engine)
        assertTrue("teleport" in names(catalogue.commands))
        assertEquals(listOf("new", "compact", "model", "effort", "context", "usage", "status", "review", "garden-plan", "tidy-notes"), names(usable))
        val skill = usable.first { it.name == "garden-plan" }
        assertEquals("skill", skill.source); assertEquals("prompt", skill.run); assertEquals("[month]", skill.argumentHint)
        assertEquals(listOf("think"), usable.first { it.name == "effort" }.aliases)
    }

    @Test fun `bad names are dropped and text is cleaned and capped`() {
        val c = ClaudeParse.catalogue(parseObject("""{"commands":[
            {"name":"Bad Name","run":"prompt"},{"name":"-dash","run":"prompt"},{"name":"/ok","run":"prompt","description":"line one\u0007\nline two","argumentHint":"${"x".repeat(60)}"},
            {"name":"long","run":"prompt","description":"${"d".repeat(200)}"}]}""")!!)
        assertEquals(listOf("ok", "long"), names(c.commands))
        assertEquals("line one line two", c.commands[0].description)
        assertEquals(40, c.commands[0].argumentHint.length)
        assertEquals(120, c.commands[1].description.length)
    }

    @Test fun `an empty or unusable list falls back to new and compact`() {
        assertEquals(listOf("new", "compact"), names(SlashCommands.usable(emptyList())))
        assertEquals(listOf("new", "compact"), names(SlashCommands.usable(listOf(CommandEntry("x", run = "warp")))))
        assertEquals(listOf("new", "compact"), names(SlashCommands.BUILTIN))
    }

    @Test fun `a command takes its argument tail`() {
        val m = SlashCommands.match("/model opus", usable)!!
        assertEquals("model", m.command.name); assertEquals("opus", m.args)
        val c = SlashCommands.match("  /compact keep the garden notes  ", usable)!!
        assertEquals("compact", c.command.name); assertEquals("keep the garden notes", c.args)
        assertEquals("", SlashCommands.match("/compact", usable)!!.args)
        assertEquals("effort", SlashCommands.match("/THINK high", usable)!!.command.name)
        assertEquals("garden-plan", SlashCommands.match("/garden-plan march", usable)!!.command.name)
        assertEquals("anything after a prompt command goes along", "x y", SlashCommands.match("/review x y", usable)!!.args)
    }

    @Test fun `a command without arguments followed by text is a message`() {
        assertNull(SlashCommands.match("/new thing", usable))
        assertNull(SlashCommands.match("/usage please", usable))
        assertNull(SlashCommands.match("hello /new", usable))
        assertNull(SlashCommands.match("/nope", usable))
    }

    @Test fun `the popup lists exact, then name prefixes, then aliases`() {
        assertEquals(names(usable), names(SlashCommands.suggest("/", usable)))
        assertEquals(listOf("compact", "context"), names(SlashCommands.suggest("/co", usable)))
        assertEquals(listOf("tidy-notes", "effort"), names(SlashCommands.suggest("/t", usable)))
        assertTrue(SlashCommands.suggest("/model x", usable).isEmpty())
        assertTrue(SlashCommands.suggest("model", usable).isEmpty())
    }

    @Test fun `Send runs an exact command or the top match of a bare prefix`() {
        assertEquals("model", SlashCommands.forSend("/model sonnet", usable)!!.command.name)
        assertEquals("compact", SlashCommands.forSend("/co", usable)!!.command.name)
        assertEquals("usage", SlashCommands.forSend("/us", usable)!!.command.name)
        assertNull("a slash alone is a message", SlashCommands.forSend("/", usable))
        assertNull(SlashCommands.forSend("/zz", usable))
        assertNull(SlashCommands.forSend("/co and more", usable))
    }

    @Test fun `a tap runs a command without arguments and fills one that takes them`() {
        fun tap(n: String) = SlashCommands.tap(usable.first { it.name == n })
        assertEquals(SlashTap.Fill("/compact "), tap("compact"))
        assertEquals(SlashTap.Fill("/garden-plan "), tap("garden-plan"))
        assertTrue("a picker opens its sheet", tap("model") is SlashTap.Run)
        assertTrue(tap("effort") is SlashTap.Run)
        assertTrue(tap("usage") is SlashTap.Run)
        assertTrue(tap("review") is SlashTap.Run)
        assertTrue(tap("new") is SlashTap.Run)
    }

    @Test fun `pass-through rows carry a source tag`() {
        fun tag(n: String) = SlashCommands.sourceTag(usable.first { it.name == n })
        assertEquals("Skill", tag("garden-plan")); assertEquals("Command", tag("tidy-notes"))
        assertEquals("Plugin", SlashCommands.sourceTag(CommandEntry("p", source = "plugin", run = "prompt")))
        assertNull(tag("review")); assertNull(tag("model"))
    }

    @Test fun `the old built-in API keeps working`() {
        assertEquals(dev.dickey.hearth.feature.chat.SlashCommand.New, SlashCommands.parse("/new"))
        assertEquals(listOf(dev.dickey.hearth.feature.chat.SlashCommand.Compact), SlashCommands.suggest("/co"))
    }
}
