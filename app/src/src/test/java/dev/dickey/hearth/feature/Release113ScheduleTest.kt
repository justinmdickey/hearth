package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.brain.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Release113ScheduleTest {
    @Test fun `every day at 7 am`() { val s = Schedule.parse("0 7 * * *")!!; assertEquals("Every day · 7:00 AM", s.describe()); assertEquals("0 7 * * *", s.toCron()) }
    @Test fun `weekdays`() { val s = Schedule.parse("30 8 * * 1-5")!!; assertEquals("Weekdays · 8:30 AM", s.describe()); assertEquals("30 8 * * 1-5", s.toCron()) }
    @Test fun `one day`() { val s = Schedule.parse("0 19 * * 3")!!; assertEquals("Wednesday · 7:00 PM", s.describe()); assertEquals("0 19 * * 3", s.toCron()) }
    @Test fun `sunday is 0 or 7 and written as 0`() { assertEquals("Sunday · 9:00 AM", Schedule.parse("0 9 * * 0")!!.describe()); assertEquals("0 9 * * 0", Schedule.parse("0 9 * * 7")!!.toCron()) }
    @Test fun `a list of days`() { val s = Schedule.parse("0 6 * * 1,3,5")!!; assertEquals("Mon, Wed, Fri · 6:00 AM", s.describe()); assertEquals("0 6 * * 1,3,5", s.toCron()) }
    @Test fun `midnight and noon`() { assertEquals("Every day · 12:00 AM", Schedule.parse("0 0 * * *")!!.describe()); assertEquals("Every day · 12:05 PM", Schedule.parse("5 12 * * *")!!.describe()) }
    @Test fun `shapes it cannot show are not a schedule`() {
        for (c in listOf("*/15 * * * *", "0 8 1 * *", "0 8 * 6 *", "0 8 * *", "x 8 * * *", "0 25 * * *", "0 8 * * 9", "")) assertNull(c, Schedule.parse(c))
    }
    @Test fun `round trip of every set of days`() {
        for (mask in 1 until 128) { val d = (1..7).filter { mask and (1 shl (it - 1)) != 0 }.toSet(); val s = Schedule(d, 7, 5); assertEquals(d, Schedule.parse(s.toCron())!!.days) }
    }
}
