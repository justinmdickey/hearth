package dev.dickey.hearth.feature

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.feature.chat.ChatLogic
import dev.dickey.hearth.feature.chat.LastRun
import dev.dickey.hearth.feature.chat.SpeedMeter
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.asObj
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.dbl
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How fast the model writes. The cases are the desktop's too (`linux/core/tests/speed.rs`): in `speed.json` a pretend model writes at a known speed (`true`). */
class SpeedMeterTest {
    @Test fun `what is shown is what both apps show`() {
        val cases = FakePiHost().fixture("speed.json")
        assertTrue(cases.size > 10)
        for (case in cases) {
            val meter = SpeedMeter()
            case.arr("steps")!!.map { it.asObj()!! }.forEachIndexed { i, step ->
                val at = step.long("at")!!
                val place = "${case.str("name")}, step $i"
                when {
                    "event" in step -> meter.event(step.obj("event")!!, at)
                    "say" in step -> meter.event(buildJsonObject {
                        put("type", "message_update")
                        putJsonObject("assistantMessageEvent") { put("type", (step.str("kind") ?: "text") + "_delta"); put("contentIndex", step.long("index") ?: 0L); put("delta", step.str("say")) }
                    }, at)
                    "joined" in step -> step.obj("joined")!!.let { j -> meter.joined(at, j.bool("running")!!, j.arr("entries")!!.map { it.asObj()!! }) }
                    "live" in step -> assertEquals(place, step.long("live")?.toInt(), meter.live(at))
                    else -> {
                        assertEquals(place, step.str("last"), meter.last?.let(ChatLogic::lastRunLine))
                        // The average is made of counts and times: it is right to one or two in a hundred.
                        step.dbl("true")?.let { real -> assertEquals(place, real, meter.last!!.tokPerSec.toDouble(), real * 0.03) }
                    }
                }
            }
        }
    }

    @Test fun `the words, and the shorter ones where there is no room`() {
        assertEquals("42 tok/s · 1,240 tokens in 30s", ChatLogic.lastRunLine(LastRun(42, 1240, 295)))
        assertEquals("64 tok/s · 96 tokens in 1.5s", ChatLogic.lastRunLine(LastRun(64, 96, 15)))
        assertEquals(listOf("Working · 13 s · ~42 tok/s", "13 s · ~42 tok/s", "~42 tok/s"), ChatLogic.speedLines("Working · 13 s", 42))
        // What else goes on gives its place to the speed while the model writes.
        assertEquals("Working · 6 min · ~42 tok/s", ChatLogic.speedLines("Working · 6 min · 1 subagent", 42).first())
    }
}
