package dev.dickey.hearth.feature.chat

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * A figure that counts down by itself: a `stat` with `until`. The server (`hearth-ui-time.ts`) and the desktop app
 * (`rich_time.rs`) have the same rules; the shared cases are in ui-parity.json under `times` and `countdown`.
 */
object UiTime {
    private val written = Regex("^(\\d{4})-(\\d\\d)-(\\d\\d)(?:[Tt ](\\d\\d):(\\d\\d)(?::(\\d\\d)(?:\\.\\d+)?)?\\s*([Zz]|[+-]\\d\\d:?\\d\\d)?)?$")
    private val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private const val DAY = 86_400_000L

    /** What was written: the wall clock, whether it names a day and no time, and its offset if it has one. */
    private class When(val at: LocalDateTime, val day: Boolean, val offset: ZoneOffset?, val utc: Boolean)

    private fun read(until: String?): When? {
        val g = written.matchEntire(until?.trim() ?: return null)?.groupValues ?: return null
        return runCatching {
            if (g[1].toInt() < 1) return null
            fun n(i: Int) = g[i].ifEmpty { "0" }.toInt()
            val utc = g[7].equals("z", ignoreCase = true)
            val offset = when {
                utc -> ZoneOffset.UTC
                g[7].isEmpty() -> null
                else -> { val sign = if (g[7][0] == '-') -1 else 1; val minutes = g[7].takeLast(2).toInt(); if (minutes > 59) return null; ZoneOffset.ofTotalSeconds(sign * (g[7].substring(1, 3).toInt() * 60 + minutes) * 60) }
            }
            When(LocalDateTime.of(n(1), n(2), n(3), n(4), n(5), n(6)), g[4].isEmpty(), offset, utc)
        }.getOrNull()
    }

    /** The moment as it was written, in words: "Dec 31, 2026, 11:59 PM", a day alone "Dec 31, 2026". Null: it is no moment. */
    fun words(until: String?): String? {
        val w = read(until) ?: return null
        val date = "${months[w.at.monthValue - 1]} ${w.at.dayOfMonth}, ${w.at.year}"
        if (w.day) return date
        val h = w.at.hour
        return "$date, ${if (h % 12 == 0) 12 else h % 12}:${w.at.minute.toString().padStart(2, '0')} ${if (h < 12) "AM" else "PM"}${if (w.utc) " UTC" else ""}"
    }

    /** Does it name a day and no time? */
    fun isDay(until: String): Boolean = read(until)?.day == true

    /** The moment in milliseconds. Without an offset it is the time of [zone], the one of this phone. */
    fun millis(until: String, zone: ZoneId = ZoneId.systemDefault()): Long? {
        val w = read(until) ?: return null
        val at: Instant = if (w.offset != null) OffsetDateTime.of(w.at, w.offset).toInstant() else w.at.atZone(zone).toInstant()
        return at.toEpochMilli()
    }

    /** The words of a countdown and how many milliseconds they stay true. */
    data class Said(val text: String, val next: Long)

    /** The milliseconds from [now] to [at]. For a whole [day] as the clock on the wall counts them: a day of 23 or 25 hours is one day. */
    fun left(at: Long, now: Long, day: Boolean, zone: java.time.ZoneId): Long {
        fun ahead(t: Long) = if (day) zone.rules.getOffset(java.time.Instant.ofEpochMilli(t)).totalSeconds * 1000L else 0L
        return at - now + ahead(at) - ahead(now)
    }

    /**
     * The words [left] milliseconds before the moment (after it: below 0). Whole units, never rounded up. [still]: no
     * seconds, for someone who asked for less motion and for a card on Home. [day]: days are counted as on a calendar.
     */
    fun countdown(left: Long, still: Boolean, day: Boolean = false): Said {
        if (day && left > 0) { val n = (left + DAY - 1) / DAY; return Said("$n ${if (n == 1L) "day" else "days"}", left - (n - 1) * DAY) }
        if (day && left > -DAY) return Said("Today", left + DAY)
        if (left > 0) {
            val s = (left + 999) / 1000
            fun at(unit: Long, text: String) = Said(text, left - (s / unit * unit - 1) * 1000)
            val d = s / 86400; val h = s / 3600 % 24; val m = s / 60 % 60
            return when {
                d >= 7 -> at(86400, "$d days")
                d >= 1 -> at(3600, "$d ${if (d == 1L) "day" else "days"}${if (h == 0L) "" else " $h h"}")
                h >= 1 -> at(60, "$h h${if (m == 0L) "" else " $m min"}")
                !still -> at(1, "$m:${(s % 60).toString().padStart(2, '0')}")
                m >= 1 -> at(60, "$m min")
                else -> Said("Under 1 min", left)
            }
        }
        val s = -left / 1000
        fun ago(unit: Long, name: String) = Said("Ended ${s / unit} $name ago", (s / unit + 1) * unit * 1000 + left)
        return when {
            s < 60 -> Said("Just ended", 60_000 + left)
            s < 3600 -> ago(60, "min")
            s < 86400 -> ago(3600, "h")
            else -> ago(86400, if (s < 2 * 86400) "day" else "days")
        }
    }
}
