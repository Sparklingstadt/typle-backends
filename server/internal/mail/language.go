package mail

import (
	"math"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// What the weekly report needs of Intl and of next-intl: the numbers, dates and plurals of the app's languages, as the
// ICU of typle-r's Node.js writes them (mail_test.go checks every month and day against it).

// language is how a language writes the report's numbers and dates. long is a day with its month and weekday, short its
// numbers alone; months are the forms a day's month takes in long ("" where the month is a number).
type language struct {
	group, decimal string
	long, short    string
	months, days   []string
	form           func(n int) string
}

func otherAlways(int) string { return "other" }

func oneOther(n int) string {
	if n == 1 {
		return "one"
	}
	return "other"
}

func french(n int) string {
	if n == 0 || n == 1 {
		return "one"
	}
	return "other" // "many", for a million, reads "other" in the messages, which have no text of its own.
}

func russian(n int) string {
	switch ten, hundred := n%10, n%100; {
	case ten == 1 && hundred != 11:
		return "one"
	case ten >= 2 && ten <= 4 && (hundred < 12 || hundred > 14):
		return "few"
	}
	return "many"
}

// The days are Monday first.
var languages = map[string]language{
	"ja": {",", ".", "{m}月{d}日({w})", "{m}/{d}", nil, strings.Fields("月 火 水 木 金 土 日"), otherAlways},
	"en": {",", ".", "{w}, {month} {d}", "{m}/{d}", strings.Fields("January February March April May June July August September October November December"),
		strings.Fields("Mon Tue Wed Thu Fri Sat Sun"), oneOther},
	"zh-CN": {",", ".", "{m}月{d}日{w}", "{m}/{d}", nil, strings.Fields("周一 周二 周三 周四 周五 周六 周日"), otherAlways},
	"zh-TW": {",", ".", "{m}月{d}日{w}", "{m}/{d}", nil, strings.Fields("週一 週二 週三 週四 週五 週六 週日"), otherAlways},
	"ru": {"\u00a0", ",", "{w}, {d} {month}", "{dd}.{mm}", strings.Fields("января февраля марта апреля мая июня июля августа сентября октября ноября декабря"),
		strings.Fields("пн вт ср чт пт сб вс"), russian},
	"fr": {"\u202f", ",", "{w} {d} {month}", "{dd}/{mm}", strings.Fields("janvier février mars avril mai juin juillet août septembre octobre novembre décembre"),
		strings.Fields("lun. mar. mer. jeu. ven. sam. dim."), french},
}

func (l language) date(pattern string, at time.Time) string {
	day, month := at.Day(), int(at.Month())
	two := func(n int) string { return string([]byte{byte('0' + n/10), byte('0' + n%10)}) }
	name := ""
	if l.months != nil {
		name = l.months[month-1]
	}
	return strings.NewReplacer("{dd}", two(day), "{mm}", two(month), "{d}", strconv.Itoa(day), "{m}", strconv.Itoa(month), "{month}", name,
		"{w}", l.weekday(at)).Replace(pattern)
}

func (l language) weekday(at time.Time) string { return l.days[(int(at.Weekday())+6)%7] }

// number is toLocaleString of a whole number or one with a tenth, not below zero.
func (l language) number(value float64) string {
	whole, tenth, _ := strings.Cut(strconv.FormatFloat(value, 'f', -1, 64), ".")
	var b strings.Builder
	for i, digit := range whole {
		if i > 0 && (len(whole)-i)%3 == 0 {
			b.WriteString(l.group)
		}
		b.WriteRune(digit)
	}
	if tenth != "" {
		b.WriteString(l.decimal + tenth)
	}
	return b.String()
}

var (
	pluralMessage = regexp.MustCompile(`^\{count, plural, (.*)\}$`)
	pluralForm    = regexp.MustCompile(`(\w+) \{([^{}]*)\}`)
)

// plural is a message that is one ICU plural of count, the only kind the report's texts have.
func (l language) plural(message string, count int) string {
	forms := map[string]string{}
	if whole := pluralMessage.FindStringSubmatch(message); whole != nil {
		for _, form := range pluralForm.FindAllStringSubmatch(whole[1], -1) {
			forms[form[1]] = form[2]
		}
	}
	text, ok := forms[l.form(count)]
	if !ok {
		text = forms["other"]
	}
	return strings.ReplaceAll(text, "#", l.number(float64(count)))
}

// fill puts values (name, value, ...) into a message's {name}s.
func fill(message string, values ...string) string {
	pairs := make([]string, len(values))
	for i, value := range values {
		pairs[i] = value
		if i%2 == 0 {
			pairs[i] = "{" + value + "}"
		}
	}
	return strings.NewReplacer(pairs...).Replace(message)
}

// round is Math.round.
func round(value float64) float64 { return math.Floor(value + 0.5) }
