package dev.dickey.hearth.feature.brain

/**
 * An automation's schedule as a day and a time, the way the person thinks of it. The server still stores cron: this reads the
 * common shapes (every day, some days of the week, at one time) and writes them back. Anything else (every 15 minutes, a day of
 * the month) is not a [Schedule]; the editor then shows the server's own words and offers to replace it.
 * [days] are ISO weekdays, 1 = Monday to 7 = Sunday.
 */
data class Schedule(val days: Set<Int>, val hour: Int, val minute: Int) {
    fun toCron(): String {
        val d = when {
            days.size == 7 -> "*"
            days == WEEKDAYS -> "1-5"
            else -> days.sorted().joinToString(",") { (it % 7).toString() }      // cron: 0 = Sunday
        }
        return "$minute $hour * * $d"
    }

    fun describe(): String {
        val day = when {
            days.size == 7 -> "Every day"
            days == WEEKDAYS -> "Weekdays"
            days == setOf(6, 7) -> "Weekends"
            days.size == 1 -> NAMES[days.first() - 1]
            else -> days.sorted().joinToString(", ") { NAMES[it - 1].take(3) }
        }
        return "$day · ${time(hour, minute)}"
    }

    companion object {
        val WEEKDAYS = setOf(1, 2, 3, 4, 5)
        val NAMES = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        val DEFAULT = Schedule((1..7).toSet(), 8, 0)

        fun time(h: Int, m: Int) = "${(h % 12).let { if (it == 0) 12 else it }}:${"%02d".format(m)} ${if (h < 12) "AM" else "PM"}"

        fun parse(cron: String): Schedule? {
            val f = cron.trim().split(Regex("\\s+")); if (f.size != 5) return null
            val m = f[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            val h = f[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            if (f[2] != "*" || f[3] != "*") return null
            val days = HashSet<Int>()
            if (f[4] == "*") days += 1..7
            else for (part in f[4].split(',')) {
                val r = part.split('-')
                val a = r[0].toIntOrNull() ?: return null
                val b = if (r.size == 2) (r[1].toIntOrNull() ?: return null) else if (r.size == 1) a else return null
                if (a !in 0..7 || b !in 0..7 || b < a) return null
                for (x in a..b) days += if (x == 0) 7 else x
            }
            return if (days.isEmpty()) null else Schedule(days, h, m)
        }
    }
}
