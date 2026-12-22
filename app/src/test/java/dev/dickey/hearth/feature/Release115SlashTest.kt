package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.SlashCommands
import dev.dickey.hearth.feature.chat.SlashSend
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

    @Test fun `the catalogue parses in the server's order`() {
        assertEquals("claude-code", catalogue.engine)
        assertEquals(listOf("model", "usage", "context", "effort", "status", "compact", "new", "review", "simplify", "garden-plan", "tidy-notes", "notes:sync"), names(usable))
        val skill = usable.first { it.name == "garden-plan" }
        assertEquals("skill", skill.source); assertEquals("prompt", skill.run); assertEquals("[month]", skill.argumentHint)
        assertEquals("a missing argumentHint is empty", "", usable.first { it.name == "usage" }.argumentHint)
        assertNull("prompt rows have no target", usable.first { it.name == "review" }.target)
    }

    @Test fun `what the app can't run is hidden, and aliases match`() {
        val c = ClaudeParse.catalogue(parseObject("""{"engine":"claude-code","commands":[
            {"name":"effort","aliases":["think"],"description":"Set the thinking effort","argumentHint":"[level]","source":"hearth","run":"picker","target":"effort"},
            {"name":"teleport","aliases":[],"description":"Not for this app","source":"hearth","run":"warp","target":"elsewhere"},
            {"name":"rewind","aliases":[],"description":"Not for this app","source":"hearth","run":"panel","target":"rewind"}]}""")!!)
        assertEquals(listOf("effort", "teleport", "rewind"), names(c.commands))
        val u = SlashCommands.usable(c.commands)
        assertEquals(listOf("effort"), names(u))
        assertEquals("effort", SlashCommands.match("/THINK high", u)!!.command.name)
        assertEquals(listOf("effort"), names(SlashCommands.suggest("/th", u)))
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

    @Test fun `bidi controls are stripped from catalogue text`() {
        val marks = listOf(0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069, 0x200E, 0x200F).joinToString("") { it.toChar().toString() }
        assertEquals("tidy the notes", ClaudeParse.clean("tidy ${marks}the notes", 120))
        assertEquals("abc", ClaudeParse.clean("a\u202Eb\u2066c\u200F", 120))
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
        assertEquals("server order among prefixes", listOf("context", "compact"), names(SlashCommands.suggest("/co", usable)))
        assertEquals(listOf("new", "notes:sync"), names(SlashCommands.suggest("/n", usable)))
        assertEquals(listOf("new"), names(SlashCommands.suggest("/new", usable)))
        assertTrue(SlashCommands.suggest("/model x", usable).isEmpty())
        assertTrue(SlashCommands.suggest("model", usable).isEmpty())
    }

    private fun sent(text: String): String? = (SlashCommands.forSend(text, usable) as? SlashSend.Run)?.invocation?.let { it.command.name + "|" + it.args }

    @Test fun `Send runs an exact command, or a prefix only one command starts with`() {
        assertEquals("model|sonnet", sent("/model sonnet"))
        assertEquals("compact|", sent("/compact"))
        assertEquals("compact|keep the garden notes", sent("/compact keep the garden notes"))
        assertEquals("usage|", sent("/us"))
        assertEquals("model|", sent("/mo"))
        assertEquals("garden-plan|", sent("/gar"))
        assertEquals("an exact name runs even when longer names share it", "new|", sent("/new"))
    }

    @Test fun `Send does nothing on a prefix several commands share, so co never compacts`() {
        assertEquals(SlashSend.Hold, SlashCommands.forSend("/co", usable))
        assertEquals(SlashSend.Hold, SlashCommands.forSend("/c", usable))
        assertEquals(SlashSend.Hold, SlashCommands.forSend("/n", usable))
        assertEquals(SlashSend.Hold, SlashCommands.forSend("/s", usable))
        assertEquals("one built-in starts with co", "compact|", (SlashCommands.forSend("/co", SlashCommands.BUILTIN) as SlashSend.Run).invocation.let { it.command.name + "|" + it.args })
    }

    @Test fun `Send treats anything else as a message`() {
        assertEquals("a slash alone", SlashSend.Message, SlashCommands.forSend("/", usable))
        assertEquals(SlashSend.Message, SlashCommands.forSend("/zz", usable))
        assertEquals(SlashSend.Message, SlashCommands.forSend("/co and more", usable))
        assertEquals(SlashSend.Message, SlashCommands.forSend("/new thing", usable))
        assertEquals(SlashSend.Message, SlashCommands.forSend("hello /new", usable))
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

    @Test fun `the built-ins alone still parse and suggest`() {
        val b = SlashCommands.BUILTIN
        assertEquals("new", SlashCommands.match("/new", b)!!.command.name)
        assertEquals(listOf("compact"), names(SlashCommands.suggest("/co", b)))
    }
}
