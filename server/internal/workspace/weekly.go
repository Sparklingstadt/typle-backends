package workspace

import (
	"regexp"
	"slices"
	"strconv"
	"time"
	_ "time/tzdata" // The time zones readers name, where the machine has none (a container, a Vercel function).
)

// The figures of the weekly report mail follow src/lib/weeklyReport.ts. A day here is a date text (YYYY-MM-DD) of the
// reader's time zone, and a week is seven of them, named by its Monday.

const (
	maxTimeZone = 100
	topLists    = 3
	topWords    = 5
	dayLayout   = "2006-01-02"
)

// WeekTotals are the figures of one week. Accuracy is the average of the normal typing runs, nil when there were none.
type WeekTotals struct {
	Count    int      `json:"count"`
	Seconds  float64  `json:"seconds"`
	Days     int      `json:"days"`
	Accuracy *float64 `json:"accuracy"`
}

// WeeklyReport is the report of the week that starts on the Monday Week. Previous is the week before, nil when nothing
// was practised in it; DaySeconds are the seconds practised on each day, Monday first; Lists are those with the most
// runs and Words those with the most mistakes.
type WeeklyReport struct {
	WeekTotals
	Week       string       `json:"week"`
	Previous   *WeekTotals  `json:"previous"`
	DaySeconds []float64    `json:"daySeconds"`
	Lists      []ReportList `json:"lists"`
	Words      []ReportWord `json:"words"`
}

type ReportList struct {
	Name  string `json:"name"`
	Count int    `json:"count"`
}

type ReportWord struct {
	Text  string `json:"text"`
	Count int    `json:"count"`
}

// zoneOffset is a time zone named by its offset, which Intl takes too (+09:00, +0900 or +09).
var zoneOffset = regexp.MustCompile(`^([+-])([01][0-9]|2[0-3])(?::?([0-5][0-9]))?$`)

// TimeZone is the time zone name stands for (isTimeZone); ok is false for one that is not known. Intl takes a name in
// any case, this one only as it is written in the time zone database, which is how browsers name their own.
func TimeZone(name string) (zone *time.Location, ok bool) {
	if name == "" || length(name) > maxTimeZone {
		return nil, false
	}
	if match := zoneOffset.FindStringSubmatch(name); match != nil {
		hours, _ := strconv.Atoi(match[2])
		minutes, _ := strconv.Atoi(match[3])
		seconds := (hours*60 + minutes) * 60
		if match[1] == "-" {
			seconds = -seconds
		}
		return time.FixedZone(name, seconds), true
	}
	if name == "Local" { // The machine's own zone to Go, which is no name.
		return nil, false
	}
	zone, err := time.LoadLocation(name)
	return zone, err == nil
}

// AddDays is addDaysTo: the date days after day (before it when negative).
func AddDays(day string, days int) string {
	at, _ := time.Parse(dayLayout, day)
	return at.AddDate(0, 0, days).Format(dayLayout)
}

// LastEndedWeek is lastEndedWeek: the Monday of the latest week that is over in zone.
func LastEndedWeek(now time.Time, zone *time.Location) string {
	today := now.In(zone)
	sinceMonday := (int(today.Weekday()) + 6) % 7
	return AddDays(today.Format(dayLayout), -sinceMonday-7)
}

// dated is a run with the list it is of.
type dated struct {
	list   int
	record *Record
}

// Weekly is weeklyReport: the report of the week that starts on the Monday week, or nil when nothing was practised in it.
func Weekly(lists []List, week string, zone *time.Location) *WeeklyReport {
	byDay := map[string][]dated{}
	for i := range lists {
		for j := range lists[i].Records {
			record := &lists[i].Records[j]
			day := record.At.In(zone).Format(dayLayout)
			byDay[day] = append(byDay[day], dated{i, record})
		}
	}
	split := func(monday string) [][]dated {
		days := make([][]dated, 7)
		for n := range days {
			days[n] = byDay[AddDays(monday, n)]
		}
		return days
	}
	days := split(week)
	report := &WeeklyReport{WeekTotals: totals(days), Week: week, Lists: []ReportList{}, Words: []ReportWord{}}
	if report.Count == 0 {
		return nil
	}
	if previous := totals(split(AddDays(week, -7))); previous.Count > 0 {
		report.Previous = &previous
	}
	practised := map[int]map[*Record]bool{}
	for _, day := range days {
		seconds := 0.0
		for _, run := range day {
			seconds += run.record.Time
			if practised[run.list] == nil {
				practised[run.list] = map[*Record]bool{}
			}
			practised[run.list][run.record] = true
		}
		report.DaySeconds = append(report.DaySeconds, seconds)
	}
	for i := range lists {
		if inWeek := practised[i]; inWeek != nil {
			report.Lists = append(report.Lists, ReportList{Name: lists[i].Name, Count: len(inWeek)})
			report.Words = append(report.Words, missedIn(&lists[i], inWeek)...)
		}
	}
	slices.SortStableFunc(report.Lists, func(a, b ReportList) int { return b.Count - a.Count })
	slices.SortStableFunc(report.Words, func(a, b ReportWord) int { return b.Count - a.Count })
	report.Lists = report.Lists[:min(topLists, len(report.Lists))]
	report.Words = report.Words[:min(topWords, len(report.Words))]
	return report
}

func totals(days [][]dated) WeekTotals {
	var all WeekTotals
	accuracy, measured := 0.0, 0
	for _, day := range days {
		if len(day) > 0 {
			all.Days++
		}
		for _, run := range day {
			all.Count++
			all.Seconds += run.record.Time
			if run.record.Mode == "" && run.record.Accuracy != nil {
				accuracy += *run.record.Accuracy
				measured++
			}
		}
	}
	if measured > 0 {
		average := accuracy / float64(measured)
		all.Accuracy = &average
	}
	return all
}

var lineEnds = regexp.MustCompile(`[\t\n\v\f\r \x{a0}\x{1680}\x{2000}-\x{200a}\x{2028}\x{2029}\x{202f}\x{205f}\x{3000}\x{feff}]*\n[\t\n\v\f\r \x{a0}\x{1680}\x{2000}-\x{200a}\x{2028}\x{2029}\x{202f}\x{205f}\x{3000}\x{feff}]*`)

// missedIn is the mistakes of the week in the words list still has, by their text on one line. Handwriting has none to
// count.
func missedIn(list *List, inWeek map[*Record]bool) []ReportWord {
	counts, order := map[string]int{}, []string{}
	for i := range list.Records {
		record := &list.Records[i]
		if !inWeek[record] || record.Mode == WritingMode {
			continue
		}
		for _, missed := range record.Missed {
			if _, seen := counts[missed.Word]; !seen {
				order = append(order, missed.Word)
			}
			counts[missed.Word] += missed.Count
		}
	}
	var words []ReportWord
	for _, input := range order {
		at := slices.IndexFunc(list.Words, func(word Word) bool { return word.Input == input })
		if at >= 0 {
			words = append(words, ReportWord{Text: trimJS(lineEnds.ReplaceAllString(list.Words[at].Display, " ")), Count: counts[input]})
		}
	}
	return words
}
