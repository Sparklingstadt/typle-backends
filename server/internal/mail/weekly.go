package mail

import (
	"math"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/workspace"
)

// The weekly report as a mail, in HTML and in plain text, byte for byte as src/server/weeklyReportMail.ts writes it.

// ReportLinks are the pages the mail leads to: where to practise, the page that stops the mails, and the URL a mail
// program asks itself.
type ReportLinks struct{ Home, Stop, OneClick string }

type stat struct {
	label, value string
	parts        [][2]string
	note         string
}

type dayBar struct {
	name    string
	minutes float64
	text    string
}

type section struct {
	heading string
	rows    [][2]string
}

// content is what both forms of the mail say, already in the reader's language.
type content struct {
	title, reportRange     string
	stats                  []stat
	byDay                  string
	days                   []dayBar
	sections               []section
	practise, reason, stop string
}

// durationParts is durationParts of src/lib/dashboard.ts: seconds as one or two numbers with their units.
func durationParts(seconds float64) [][2]string {
	total := int64(round(seconds))
	text := func(n int64) string { return strconv.FormatInt(n, 10) }
	switch {
	case total < 60:
		return [][2]string{{text(total), "seconds"}}
	case total < 3600:
		return [][2]string{{text(total / 60), "minutes"}, {text(total % 60), "seconds"}}
	}
	return [][2]string{{text(total / 3600), "hours"}, {text(total % 3600 / 60), "minutes"}}
}

var space = regexp.MustCompile(`[\t\n\v\f\r \x{a0}\x{1680}\x{2000}-\x{200a}\x{2028}\x{2029}\x{202f}\x{205f}\x{3000}\x{feff}]+`)

func oneLine(text string) string { return strings.Trim(space.ReplaceAllString(text, " "), " ") }

func contentOf(report *workspace.WeeklyReport, locale string) (subject string, c content) {
	texts, l := textsOf[locale], languages[locale]
	t := func(key string, values ...string) string { return fill(texts.report[key], values...) }
	date := func(day string) time.Time { at, _ := time.Parse("2006-01-02", day); return at }
	first, last := date(report.Week), date(workspace.AddDays(report.Week, 6))
	signed := func(value float64, show func(float64) string) string {
		sign := "±"
		if value > 0 {
			sign = "+"
		} else if value < 0 {
			sign = "-"
		}
		return sign + show(math.Abs(value))
	}
	durationOf := func(seconds float64) [][2]string {
		parts := durationParts(seconds)
		for i := range parts {
			parts[i][1] = texts.format.Units[parts[i][1]]
		}
		return parts
	}
	duration := func(seconds float64) string {
		parts := durationOf(seconds)
		if len(parts) > 1 && parts[1][0] != "0" {
			return fill(texts.format.Time.Two, "first", parts[0][0], "firstUnit", parts[0][1], "second", parts[1][0], "secondUnit", parts[1][1])
		}
		return fill(texts.format.Time.One, "value", parts[0][0], "unit", parts[0][1])
	}
	accuracy := func(value float64) string { return l.number(round(value*10) / 10) }
	runs := func(count float64) string { return l.plural(texts.report["runs"], int(count)) }
	dayCount := func(count int) string { return l.plural(texts.report["dayCount"], count) }

	count := stat{label: t("count"), value: runs(float64(report.Count)),
		parts: [][2]string{{l.number(float64(report.Count)), l.plural(texts.report["countUnit"], report.Count)}}}
	spent := stat{label: t("time"), value: duration(report.Seconds), parts: durationOf(report.Seconds)}
	days := stat{label: t("days"), value: dayCount(report.Days),
		parts: [][2]string{{l.number(float64(report.Days)), l.plural(texts.report["daysUnit"], report.Days)}}}
	exact := stat{label: t("accuracy"), value: "―", parts: [][2]string{{"―", ""}}}
	if report.Accuracy != nil {
		exact.value, exact.parts = accuracy(*report.Accuracy)+"%", [][2]string{{accuracy(*report.Accuracy), "%"}}
	}
	if previous := report.Previous; previous != nil {
		count.note = t("change", "value", signed(float64(report.Count-previous.Count), runs))
		spent.note = t("change", "value", signed(round(report.Seconds)-round(previous.Seconds), duration))
		days.note = t("before", "value", dayCount(previous.Days))
		if previous.Accuracy != nil {
			exact.note = t("before", "value", accuracy(*previous.Accuracy)+"%")
		}
	}

	c = content{title: t("title"), reportRange: t("range", "start", l.date(l.long, first), "end", l.date(l.long, last)),
		stats: []stat{count, spent, days, exact}, byDay: t("byDay"), practise: t("practise"), reason: t("reason"), stop: t("stop")}
	for n, seconds := range report.DaySeconds {
		// A day with any practice shows at least a minute.
		minutes := 0.0
		if seconds > 0 {
			minutes = max(1, round(seconds/60))
		}
		c.days = append(c.days, dayBar{l.weekday(first.AddDate(0, 0, n)), minutes,
			fill(texts.format.Time.One, "value", l.number(minutes), "unit", texts.format.Units["minutes"])})
	}
	lists, words := section{heading: t("lists")}, section{heading: t("words")}
	for _, list := range report.Lists {
		lists.rows = append(lists.rows, [2]string{oneLine(list.Name), runs(float64(list.Count))})
	}
	for _, word := range report.Words {
		words.rows = append(words.rows, [2]string{oneLine(word.Text), l.plural(texts.report["mistakes"], word.Count)})
	}
	for _, part := range []section{lists, words} {
		if len(part.rows) > 0 {
			c.sections = append(c.sections, part)
		}
	}
	return t("subject", "start", l.date(l.short, first), "end", l.date(l.short, last)), c
}

func textOf(c content, links ReportLinks) string {
	lines := func(n int, line func(int) string) string {
		all := make([]string, n)
		for i := range all {
			all[i] = line(i)
		}
		return strings.Join(all, "\n")
	}
	parts := []string{
		c.title + "\n" + c.reportRange,
		lines(len(c.stats), func(i int) string {
			line := c.stats[i].label + ": " + c.stats[i].value
			if c.stats[i].note != "" {
				line += " (" + c.stats[i].note + ")"
			}
			return line
		}),
		c.byDay + "\n" + lines(len(c.days), func(i int) string { return c.days[i].name + ": " + c.days[i].text }),
	}
	for _, part := range c.sections {
		parts = append(parts, part.heading+"\n"+lines(len(part.rows), func(i int) string { return "- " + part.rows[i][0] + ": " + part.rows[i][1] }))
	}
	parts = append(parts, c.practise+": "+links.Home, c.reason+"\n"+c.stop+": "+links.Stop)
	return strings.Join(parts, "\n\n") + "\n"
}

// The colors of the app's light theme, as the hex values mail programs understand.
const (
	blue, ink, muted, line, page = "#1f62b5", "#171717", "#6b6b6b", "#e5e5e5", "#f5f5f5"
	barHeight                    = 72
)

var fonts = map[string]string{
	"ja":    "'Hiragino Sans','Yu Gothic UI',Meiryo,",
	"zh-CN": "'PingFang SC','Microsoft YaHei',",
	"zh-TW": "'PingFang TC','Microsoft JhengHei',",
}

var escaper = strings.NewReplacer("&", "&amp;", "<", "&lt;", ">", "&gt;", `"`, "&quot;", "'", "&#39;")

func htmlOf(c content, subject, locale string, links ReportLinks) string {
	font := "font-family:-apple-system,'Segoe UI'," + fonts[locale] + "sans-serif"
	text := escaper.Replace
	table := func(style, rows string) string {
		return `<table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="` + style + `">` + rows + `</table>`
	}
	heading := func(value string) string {
		return `<h2 style="margin:28px 0 6px;` + font + `;font-size:16px;font-weight:700;color:` + ink + `">` + text(value) + `</h2>`
	}

	stats := make([]string, len(c.stats))
	for i, item := range c.stats {
		parts := make([]string, len(item.parts))
		for j, part := range item.parts {
			parts[j] = text(part[0]) + `<span style="font-size:14px;font-weight:400"> ` + text(part[1]) + `</span>`
		}
		note := "&nbsp;"
		if item.note != "" {
			note = text(item.note)
		}
		stats[i] = `<td width="50%" valign="top" style="padding:6px">` + table("border:1px solid "+line+";border-radius:12px",
			`<tr><td style="padding:14px 16px;`+font+`"><div style="font-size:13px;color:`+muted+`">`+text(item.label)+
				`</div><div style="font-size:26px;font-weight:700;color:`+ink+`;line-height:36px">`+strings.Join(parts, " ")+
				`</div><div style="font-size:13px;color:`+muted+`">`+note+`</div></td></tr>`) + `</td>`
	}
	most := 0.0
	for _, day := range c.days {
		most = max(most, day.minutes)
	}
	var bars, names strings.Builder
	for _, day := range c.days {
		label, height, color := "", 2.0, line
		if day.minutes > 0 {
			label, height, color = text(day.text), max(4, round(day.minutes/most*barHeight)), blue
		}
		bars.WriteString(`<td align="center" valign="bottom" style="padding:0 4px;` + font + `;font-size:12px;color:` + muted + `"><div style="line-height:18px">` + label + `</div>` +
			`<div style="height:` + strconv.Itoa(int(height)) + `px;width:100%;max-width:44px;background:` + color + `;border-radius:4px 4px 0 0;font-size:0;line-height:0">&nbsp;</div></td>`)
		names.WriteString(`<td align="center" style="border-top:1px solid ` + line + `;padding-top:6px;` + font + `;font-size:12px;color:` + muted + `">` + text(day.name) + `</td>`)
	}

	card := []string{
		`<div style="` + font + `;font-size:15px;font-weight:700;color:` + blue + `">Typle</div>`,
		`<h1 style="margin:8px 0 2px;` + font + `;font-size:22px;color:` + ink + `">` + text(c.title) + `</h1>`,
		`<div style="margin-bottom:16px;` + font + `;font-size:14px;color:` + muted + `">` + text(c.reportRange) + `</div>`,
		table("", `<tr>`+strings.Join(stats[:2], "")+`</tr><tr>`+strings.Join(stats[2:], "")+`</tr>`),
		heading(c.byDay),
		table("table-layout:fixed", `<tr>`+bars.String()+`</tr><tr>`+names.String()+`</tr>`),
	}
	for _, part := range c.sections {
		var rows strings.Builder
		for n, row := range part.rows {
			border := ""
			if n < len(part.rows)-1 {
				border = "border-bottom:1px solid " + line + ";"
			}
			rows.WriteString(`<tr><td style="padding:10px 0;` + border + font + `;font-size:15px;color:` + ink + `;word-break:break-word;overflow-wrap:anywhere">` + text(row[0]) + `</td>` +
				`<td align="right" style="padding:10px 0 10px 12px;` + border + font + `;font-size:14px;color:` + muted + `;white-space:nowrap">` + text(row[1]) + `</td></tr>`)
		}
		card = append(card, heading(part.heading)+table("", rows.String()))
	}
	card = append(card, `<table role="presentation" align="center" cellpadding="0" cellspacing="0" style="margin:28px auto 4px"><tr><td style="background:`+blue+
		`;border-radius:10px"><a href="`+text(links.Home)+`" style="display:inline-block;padding:13px 28px;`+font+`;font-size:15px;font-weight:700;color:#ffffff;text-decoration:none">`+
		text(c.practise)+`</a></td></tr></table>`)

	inner := table("max-width:560px;background:#ffffff;border-radius:16px", `<tr><td align="left" style="padding:28px 24px">`+"\n"+strings.Join(card, "\n")+"\n"+`</td></tr>`)
	return "<!DOCTYPE html>\n<html lang=\"" + locale + "\">\n" +
		`<head><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>` + text(subject) + "</title></head>\n" +
		`<body style="margin:0;padding:0;background:` + page + "\">\n" +
		table("background:"+page, `<tr><td align="center" style="padding:24px 12px">`+"\n"+inner+"\n"+
			`<div style="max-width:560px;padding:16px 12px;`+font+`;font-size:12px;line-height:20px;color:`+muted+`">`+text(c.reason)+
			`<br><a href="`+text(links.Stop)+`" style="color:`+muted+`">`+text(c.stop)+"</a></div>\n</td></tr>") +
		"\n</body>\n</html>\n"
}

// Weekly is weeklyReportMail: the mail of report in locale. Names and words come from the reader's lists, so all text of
// the HTML is escaped.
func Weekly(report *workspace.WeeklyReport, locale string, links ReportLinks) Mail {
	locale = KnownLocale(locale)
	subject, c := contentOf(report, locale)
	return Mail{Subject: subject, Text: textOf(c, links), HTML: htmlOf(c, subject, locale, links),
		// RFC 8058: the mail program's own "unsubscribe" posts to this URL, without the reader opening a page.
		Headers: map[string]string{"List-Unsubscribe": "<" + links.OneClick + ">", "List-Unsubscribe-Post": "List-Unsubscribe=One-Click"}}
}
