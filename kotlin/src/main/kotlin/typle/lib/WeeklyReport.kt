package typle.lib

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters

// server/internal/workspace/weekly.go: the figures of the weekly report mail (src/lib/weeklyReport.ts). A day here is a
// date of the reader's time zone, and a week is seven of them, named by its Monday.

/** The figures of one week. accuracy is the average of the normal typing runs, null when there were none. */
open class WeekTotals(val count: Int, val seconds: Double, val days: Int, val accuracy: Double?)

/**
 * The report of the week that starts on the Monday week. previous is the week before, null when nothing was practised in
 * it; daySeconds are the seconds practised on each day, Monday first; lists (names) are those with the most runs and words
 * (texts) those with the most mistakes, with their counts.
 */
class WeeklyReport(
    totals: WeekTotals, val week: LocalDate, val previous: WeekTotals?, val daySeconds: List<Double>,
    val lists: List<Pair<String, Int>>, val words: List<Pair<String, Int>>,
) : WeekTotals(totals.count, totals.seconds, totals.days, totals.accuracy) {
    companion object {
        private const val MAX_TIME_ZONE = 100
        private const val TOP_LISTS = 3
        private const val TOP_WORDS = 5

        /** The names of the time zone database in any case, as Intl takes them. */
        private val zones by lazy { ZoneId.getAvailableZoneIds().associateBy { it.lowercase() } }
        private val offset = Regex("([+-])([01][0-9]|2[0-3])(?::?([0-5][0-9]))?")

        /** The time zone name stands for (isTimeZone), or an offset (+09:00, +0900, +09); null for one that is not known. */
        fun timeZone(name: String): ZoneId? {
            if (name.isEmpty() || name.length > MAX_TIME_ZONE) return null
            val match = offset.matchEntire(name) ?: return zones[name.lowercase()]?.let(ZoneId::of)
            val (sign, hours, minutes) = match.destructured
            val seconds = (hours.toInt() * 60 + (minutes.ifEmpty { "0" }).toInt()) * 60
            // An offset past 18 hours, which no place has, is more than ZoneOffset holds.
            return try { ZoneOffset.ofTotalSeconds(if (sign == "-") -seconds else seconds) } catch (_: Exception) { null }
        }

        /** lastEndedWeek: the Monday of the latest week that is over in zone. */
        fun lastEndedWeek(now: Instant, zone: ZoneId): LocalDate =
            LocalDate.ofInstant(now, zone).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusDays(7)

        private class Run(val list: Int, val record: JsObject) {
            val time get() = record["time"] as Double
            val mode get() = prop(record, "mode") as? String
        }

        private fun totals(days: List<List<Run>>): WeekTotals {
            val runs = days.flatten()
            val accuracies = runs.filter { it.mode == null }.mapNotNull { prop(it.record, "accuracy") as? Double }
            return WeekTotals(runs.size, runs.fold(0.0) { sum, run -> sum + run.time }, days.count { it.isNotEmpty() },
                if (accuracies.isEmpty()) null else accuracies.fold(0.0) { sum, value -> sum + value } / accuracies.size)
        }

        /** weeklyReport: the report of the week that starts on the Monday week, or null when nothing was practised in it. */
        fun of(lists: List<JsObject>, week: LocalDate, zone: ZoneId): WeeklyReport? {
            val byDay = lists.flatMapIndexed { i, list -> (list["records"] as JsArray).map { Run(i, it as JsObject) } }
                .groupBy { LocalDate.ofInstant(Instant.ofEpochMilli(JsDate.parse(it.record["date"] as String).toLong()), zone) }
            fun split(monday: LocalDate) = (0L..6L).map { byDay[monday.plusDays(it)] ?: emptyList() }
            val days = split(week)
            val totals = totals(days)
            if (totals.count == 0) return null
            // By identity: two runs may be saved alike.
            val inWeek = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<JsObject, Boolean>())
            days.flatten().forEach { inWeek += it.record }
            val practised = lists.map { list -> list to (list["records"] as JsArray).filter { it in inWeek } }.filter { it.second.isNotEmpty() }
            return WeeklyReport(
                totals, week, totals(split(week.minusDays(7))).takeIf { it.count > 0 },
                days.map { day -> day.fold(0.0) { sum, run -> sum + run.time } },
                practised.map { (list, records) -> list["name"] as String to records.size }.sortedByDescending { it.second }.take(TOP_LISTS),
                practised.flatMap { (list, records) -> missedIn(list, records) }.sortedByDescending { it.second }.take(TOP_WORDS),
            )
        }

        private const val SPACE = "[\\t\\n\\u000B\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]"
        private val lineEnds = Regex("$SPACE*\\n$SPACE*")

        /** The mistakes of the week in the words list still has, by their text on one line. Handwriting has none to count. */
        private fun missedIn(list: JsObject, records: List<Any?>): List<Pair<String, Int>> {
            val counts = LinkedHashMap<String, Int>()
            for (record in records) {
                if (prop(record, "mode") == "writing") continue
                for (missed in prop(record, "missed") as? JsArray ?: continue) {
                    counts.merge(prop(missed, "word") as String, (prop(missed, "count") as Double).toInt(), Int::plus)
                }
            }
            return counts.mapNotNull { (input, count) ->
                val word = (list["words"] as JsArray).firstOrNull { prop(it, "input") == input } ?: return@mapNotNull null
                lineEnds.replace(prop(word, "display") as String, " ").jsTrim() to count
            }
        }
    }
}
