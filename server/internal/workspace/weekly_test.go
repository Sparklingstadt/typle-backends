package workspace

import (
	"encoding/json"
	"os"
	"reflect"
	"testing"
	"time"
)

// What typle-r's weeklyReport, isTimeZone and lastEndedWeek answer (scripts/make-email-fixtures.cjs).

func TestWeeklyMatchesTypleR(t *testing.T) {
	t.Setenv("TZ", "UTC")
	data, err := os.ReadFile("../../../tests/generated/weekly-report.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixture struct {
		Lists   json.RawMessage
		Reports []struct {
			Week, TimeZone string
			Report         *WeeklyReport
		}
	}
	if err := json.Unmarshal(data, &fixture); err != nil || len(fixture.Reports) == 0 {
		t.Fatalf("fixture: %v", err)
	}
	lists, err := DecodeLists(fixture.Lists)
	if err != nil {
		t.Fatal(err)
	}
	for _, item := range fixture.Reports {
		zone, ok := TimeZone(item.TimeZone)
		if !ok {
			t.Fatalf("no time zone %s", item.TimeZone)
		}
		if got := Weekly(lists, item.Week, zone); !reflect.DeepEqual(got, item.Report) {
			gotJSON, _ := json.Marshal(got)
			wantJSON, _ := json.Marshal(item.Report)
			t.Errorf("%s in %s:\n got %s\nwant %s", item.Week, item.TimeZone, gotJSON, wantJSON)
		}
	}
}

func TestTimeZonesMatchTypleR(t *testing.T) {
	data, err := os.ReadFile("../../../tests/generated/email-login.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixture struct {
		TimeZones []struct {
			Input  string
			Output bool
		}
		LastEndedWeek []struct {
			Now            time.Time
			TimeZone, Week string
		}
	}
	if err := json.Unmarshal(data, &fixture); err != nil || len(fixture.TimeZones) == 0 || len(fixture.LastEndedWeek) == 0 {
		t.Fatalf("fixture: %v", err)
	}
	for _, item := range fixture.TimeZones {
		if _, ok := TimeZone(item.Input); ok != item.Output {
			t.Errorf("TimeZone(%q) = %v", item.Input, ok)
		}
	}
	for _, item := range fixture.LastEndedWeek {
		zone, _ := TimeZone(item.TimeZone)
		if got := LastEndedWeek(item.Now, zone); got != item.Week {
			t.Errorf("LastEndedWeek(%v, %s) = %s, want %s", item.Now, item.TimeZone, got, item.Week)
		}
	}
}
