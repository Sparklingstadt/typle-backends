package typle.mail

import typle.lib.WeekTotals
import typle.lib.WeeklyReport
import typle.lib.jsNumber
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

// server/internal/mail/language.go and weekly.go: the weekly report as a mail, in HTML and in plain text, byte for byte as
// src/server/weeklyReportMail.ts writes it.

/**
 * How a language writes the report's numbers and dates, as the ICU of typle-r's Node.js does (the JDK's own locale data
 * differs from version to version; WeeklyMailTest checks every month and day against typle-r's). long is a day with its
 * month and weekday, short its numbers alone; months are the forms a day's month takes in long, days are Monday first.
 */
private class Language(
    private val group: String, private val decimal: String, val long: String, val short: String, months: String, days: String,
    private val form: (Int) -> String,
) {
    private val months = months.split(' ')
    private val days = days.split(' ')

    fun weekday(day: LocalDate) = days[day.dayOfWeek.value - 1]

    private val field = Regex("\\{(\\w+)}")
    fun date(pattern: String, day: LocalDate) = field.replace(pattern) {
        when (it.groupValues[1]) {
            "d" -> day.dayOfMonth.toString()
            "dd" -> day.dayOfMonth.toString().padStart(2, '0')
            "m" -> day.monthValue.toString()
            "mm" -> day.monthValue.toString().padStart(2, '0')
            "month" -> months[day.monthValue - 1]
            else -> weekday(day)
        }
    }

    /** toLocaleString of a whole number or one with a tenth, not below zero. */
    fun number(value: Double): String {
        val text = jsNumber(value)
        val whole = text.substringBefore('.').reversed().chunked(3).joinToString(group.reversed()).reversed()
        return if ('.' in text) whole + decimal + text.substringAfter('.') else whole
    }

    private val pluralForm = Regex("(\\w+) \\{([^{}]*)}")

    /** A message that is one ICU plural of count, the only kind the report's texts have. */
    fun plural(message: Any?, count: Int): String {
        val forms = pluralForm.findAll((message as String).removePrefix("{count, plural, ")).associate { it.groupValues[1] to it.groupValues[2] }
        return (forms[form(count)] ?: forms.getValue("other")).replace("#", number(count.toDouble()))
    }
}

private fun russian(n: Int): String = when {
    n % 10 == 1 && n % 100 != 11 -> "one"
    n % 10 in 2..4 && n % 100 !in 12..14 -> "few"
    else -> "many"
}

private val languages = mapOf(
    "ja" to Language(",", ".", "{m}月{d}日({w})", "{m}/{d}", "", "月 火 水 木 金 土 日") { "other" },
    "en" to Language(",", ".", "{w}, {month} {d}", "{m}/{d}", "January February March April May June July August September October November December",
        "Mon Tue Wed Thu Fri Sat Sun") { if (it == 1) "one" else "other" },
    "zh-CN" to Language(",", ".", "{m}月{d}日{w}", "{m}/{d}", "", "周一 周二 周三 周四 周五 周六 周日") { "other" },
    "zh-TW" to Language(",", ".", "{m}月{d}日{w}", "{m}/{d}", "", "週一 週二 週三 週四 週五 週六 週日") { "other" },
    "ru" to Language("\u00a0", ",", "{w}, {d} {month}", "{dd}.{mm}", "января февраля марта апреля мая июня июля августа сентября октября ноября декабря",
        "пн вт ср чт пт сб вс", ::russian),
    // "many", for a million, reads "other" in the messages, which have no text of its own.
    "fr" to Language("\u202f", ",", "{w} {d} {month}", "{dd}/{mm}", "janvier février mars avril mai juin juillet août septembre octobre novembre décembre",
        "lun. mar. mer. jeu. ven. sam. dim.") { if (it == 0 || it == 1) "one" else "other" },
)

/** The pages the mail leads to: where to practise, the page that stops the mails, and the URL a mail program asks itself. */
data class ReportLinks(val home: String, val stop: String, val oneClick: String)

/** Math.round. */
private fun round(value: Double) = floor(value + 0.5)

object WeeklyMail {
    private class Stat(val label: String, val value: String, val parts: List<Pair<String, String>>, val note: String)
    private class Day(val name: String, val minutes: Double, val text: String)
    private class Section(val heading: String, val rows: List<Pair<String, String>>)

    /** What both forms of the mail say, already in the reader's language. */
    private class Content(
        val subject: String, val title: String, val range: String, val stats: List<Stat>, val byDay: String, val days: List<Day>,
        val sections: List<Section>, val practise: String, val reason: String, val stop: String,
    )

    /** durationParts of src/lib/dashboard.ts: seconds as one or two numbers with their units. */
    private fun durationParts(seconds: Double): List<Pair<String, String>> {
        val total = round(seconds).toLong()
        return when {
            total < 60 -> listOf("$total" to "seconds")
            total < 3600 -> listOf("${total / 60}" to "minutes", "${total % 60}" to "seconds")
            else -> listOf("${total / 3600}" to "hours", "${total % 3600 / 60}" to "minutes")
        }
    }

    private val placeholder = Regex("\\{(\\w+)}")

    /** Puts values into a message's {name}s. */
    private fun fill(message: Any?, vararg values: Pair<String, String>): String {
        val named = values.toMap()
        return placeholder.replace(message as String) { named[it.groupValues[1]] ?: it.value }
    }

    private val space = Regex("[\\t\\n\\u000B\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]+")
    private fun oneLine(text: String) = space.replace(text, " ").trim(' ')

    private fun contentOf(report: WeeklyReport, locale: String): Content {
        val texts = Texts.of(locale)
        val l = languages.getValue(locale)
        fun t(key: String, vararg values: Pair<String, String>) = fill(texts.report[key], *values)
        fun signed(value: Double, show: (Double) -> String) = (if (value > 0) "+" else if (value < 0) "-" else "±") + show(abs(value))
        fun durationOf(seconds: Double) = durationParts(seconds).map { (value, unit) -> value to texts.units[unit] as String }
        fun duration(seconds: Double): String {
            val parts = durationOf(seconds)
            val (first, unit) = parts[0]
            if (parts.size < 2 || parts[1].first == "0") return fill(texts.time["one"], "value" to first, "unit" to unit)
            return fill(texts.time["two"], "first" to first, "firstUnit" to unit, "second" to parts[1].first, "secondUnit" to parts[1].second)
        }
        fun accuracy(value: Double) = l.number(round(value * 10) / 10)
        fun runs(count: Double) = l.plural(texts.report["runs"], count.toInt())
        fun dayCount(count: Int) = l.plural(texts.report["dayCount"], count)
        val previous: WeekTotals? = report.previous
        val exact = report.accuracy
        val last = report.week.plusDays(6)
        return Content(
            subject = t("subject", "start" to l.date(l.short, report.week), "end" to l.date(l.short, last)),
            title = t("title"),
            range = t("range", "start" to l.date(l.long, report.week), "end" to l.date(l.long, last)),
            stats = listOf(
                Stat(t("count"), runs(report.count.toDouble()), listOf(l.number(report.count.toDouble()) to l.plural(texts.report["countUnit"], report.count)),
                    previous?.let { t("change", "value" to signed((report.count - it.count).toDouble(), ::runs)) } ?: ""),
                Stat(t("time"), duration(report.seconds), durationOf(report.seconds),
                    previous?.let { t("change", "value" to signed(round(report.seconds) - round(it.seconds), ::duration)) } ?: ""),
                Stat(t("days"), dayCount(report.days), listOf(l.number(report.days.toDouble()) to l.plural(texts.report["daysUnit"], report.days)),
                    previous?.let { t("before", "value" to dayCount(it.days)) } ?: ""),
                Stat(t("accuracy"), if (exact == null) "―" else accuracy(exact) + "%", listOf(if (exact == null) "―" to "" else accuracy(exact) to "%"),
                    previous?.accuracy?.let { t("before", "value" to accuracy(it) + "%") } ?: ""),
            ),
            byDay = t("byDay"),
            days = report.daySeconds.mapIndexed { n, seconds ->
                // A day with any practice shows at least a minute.
                val minutes = if (seconds > 0) max(1.0, round(seconds / 60)) else 0.0
                Day(l.weekday(report.week.plusDays(n.toLong())), minutes, fill(texts.time["one"], "value" to l.number(minutes), "unit" to texts.units["minutes"] as String))
            },
            sections = listOf(
                Section(t("lists"), report.lists.map { (name, count) -> oneLine(name) to runs(count.toDouble()) }),
                Section(t("words"), report.words.map { (text, count) -> oneLine(text) to l.plural(texts.report["mistakes"], count) }),
            ).filter { it.rows.isNotEmpty() },
            practise = t("practise"), reason = t("reason"), stop = t("stop"),
        )
    }

    private fun textOf(c: Content, links: ReportLinks): String = (
        listOf(
            "${c.title}\n${c.range}",
            c.stats.joinToString("\n") { "${it.label}: ${it.value}" + if (it.note.isEmpty()) "" else " (${it.note})" },
            "${c.byDay}\n" + c.days.joinToString("\n") { "${it.name}: ${it.text}" },
        ) + c.sections.map { section -> "${section.heading}\n" + section.rows.joinToString("\n") { (name, count) -> "- $name: $count" } } +
            listOf("${c.practise}: ${links.home}", "${c.reason}\n${c.stop}: ${links.stop}")
        ).joinToString("\n\n") + "\n"

    // The colors of the app's light theme, as the hex values mail programs understand.
    private const val BLUE = "#1f62b5"
    private const val INK = "#171717"
    private const val MUTED = "#6b6b6b"
    private const val LINE = "#e5e5e5"
    private const val PAGE = "#f5f5f5"
    private const val BAR_HEIGHT = 72
    private val fonts = mapOf(
        "ja" to "'Hiragino Sans','Yu Gothic UI',Meiryo,", "zh-CN" to "'PingFang SC','Microsoft YaHei',", "zh-TW" to "'PingFang TC','Microsoft JhengHei',",
    )

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    private fun table(style: String, rows: String) = """<table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="$style">$rows</table>"""

    private fun htmlOf(c: Content, locale: String, links: ReportLinks): String {
        val font = "font-family:-apple-system,'Segoe UI',${fonts[locale] ?: ""}sans-serif"
        fun heading(text: String) = """<h2 style="margin:28px 0 6px;$font;font-size:16px;font-weight:700;color:$INK">${escape(text)}</h2>"""

        val stats = c.stats.map { stat ->
            val parts = stat.parts.joinToString(" ") { (value, unit) -> """${escape(value)}<span style="font-size:14px;font-weight:400"> ${escape(unit)}</span>""" }
            """<td width="50%" valign="top" style="padding:6px">""" + table(
                "border:1px solid $LINE;border-radius:12px",
                """<tr><td style="padding:14px 16px;$font"><div style="font-size:13px;color:$MUTED">${escape(stat.label)}</div>""" +
                    """<div style="font-size:26px;font-weight:700;color:$INK;line-height:36px">$parts</div>""" +
                    """<div style="font-size:13px;color:$MUTED">${if (stat.note.isEmpty()) "&nbsp;" else escape(stat.note)}</div></td></tr>""",
            ) + "</td>"
        }
        val most = c.days.maxOf { it.minutes }
        val bars = c.days.joinToString("") { day ->
            val height = if (day.minutes > 0) max(4.0, round(day.minutes / most * BAR_HEIGHT)).toInt() else 2
            """<td align="center" valign="bottom" style="padding:0 4px;$font;font-size:12px;color:$MUTED"><div style="line-height:18px">${if (day.minutes > 0) escape(day.text) else ""}</div>""" +
                """<div style="height:${height}px;width:100%;max-width:44px;background:${if (day.minutes > 0) BLUE else LINE};border-radius:4px 4px 0 0;font-size:0;line-height:0">&nbsp;</div></td>"""
        }
        val names = c.days.joinToString("") {
            """<td align="center" style="border-top:1px solid $LINE;padding-top:6px;$font;font-size:12px;color:$MUTED">${escape(it.name)}</td>"""
        }
        fun section(s: Section) = heading(s.heading) + table("", s.rows.withIndex().joinToString("") { (n, row) ->
            val border = if (n < s.rows.size - 1) "border-bottom:1px solid $LINE;" else ""
            """<tr><td style="padding:10px 0;$border$font;font-size:15px;color:$INK;word-break:break-word;overflow-wrap:anywhere">${escape(row.first)}</td>""" +
                """<td align="right" style="padding:10px 0 10px 12px;$border$font;font-size:14px;color:$MUTED;white-space:nowrap">${escape(row.second)}</td></tr>"""
        })

        val card = listOf(
            """<div style="$font;font-size:15px;font-weight:700;color:$BLUE">Typle</div>""",
            """<h1 style="margin:8px 0 2px;$font;font-size:22px;color:$INK">${escape(c.title)}</h1>""",
            """<div style="margin-bottom:16px;$font;font-size:14px;color:$MUTED">${escape(c.range)}</div>""",
            table("", "<tr>${stats[0]}${stats[1]}</tr><tr>${stats[2]}${stats[3]}</tr>"),
            heading(c.byDay),
            table("table-layout:fixed", "<tr>$bars</tr><tr>$names</tr>"),
        ) + c.sections.map(::section) +
            ("""<table role="presentation" align="center" cellpadding="0" cellspacing="0" style="margin:28px auto 4px"><tr><td style="background:$BLUE;border-radius:10px">""" +
                """<a href="${escape(links.home)}" style="display:inline-block;padding:13px 28px;$font;font-size:15px;font-weight:700;color:#ffffff;text-decoration:none">${escape(c.practise)}</a></td></tr></table>""")
        val inner = table("max-width:560px;background:#ffffff;border-radius:16px",
            """<tr><td align="left" style="padding:28px 24px">""" + "\n" + card.joinToString("\n") + "\n</td></tr>")
        return "<!DOCTYPE html>\n<html lang=\"$locale\">\n" +
            """<head><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>${escape(c.subject)}</title></head>""" + "\n" +
            """<body style="margin:0;padding:0;background:$PAGE">""" + "\n" +
            table("background:$PAGE", """<tr><td align="center" style="padding:24px 12px">""" + "\n$inner\n" +
                """<div style="max-width:560px;padding:16px 12px;$font;font-size:12px;line-height:20px;color:$MUTED">${escape(c.reason)}""" +
                """<br><a href="${escape(links.stop)}" style="color:$MUTED">${escape(c.stop)}</a></div>""" + "\n</td></tr>") +
            "\n</body>\n</html>\n"
    }

    /** weeklyReportMail: the mail of report in locale. Names and words come from the reader's lists, so all text of the HTML is escaped. */
    fun of(report: WeeklyReport, locale: String, links: ReportLinks): Mail {
        val known = Locales.known(locale)
        val content = contentOf(report, known)
        return Mail(content.subject, textOf(content, links), htmlOf(content, known, links),
            // RFC 8058: the mail program's own "unsubscribe" posts to this URL, without the reader opening a page.
            linkedMapOf("List-Unsubscribe" to "<${links.oneClick}>", "List-Unsubscribe-Post" to "List-Unsubscribe=One-Click"))
    }
}
