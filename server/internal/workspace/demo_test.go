package workspace

import (
	"encoding/json"
	"os"
	"reflect"
	"testing"
	"time"
)

// demoFixture is testdata/demo-workspace.json, which scripts/make-demo-fixture.cjs makes from typle-r's demoWorkspace.
type demoFixture struct {
	Now       string          `json:"now"`
	Lists     json.RawMessage `json:"lists"`
	Packs     json.RawMessage `json:"packs"`
	Devices   json.RawMessage `json:"devices"`
	Interests json.RawMessage `json:"interests"`
}

// asValue reads JSON as values, so that two texts are equal when their data is (key order and spacing do not count).
func asValue(t *testing.T, name string, data []byte) any {
	t.Helper()
	var value any
	if err := json.Unmarshal(data, &value); err != nil {
		t.Fatalf("%s: %v", name, err)
	}
	return value
}

func TestDemoWorkspaceMatchesTypleR(t *testing.T) {
	data, err := os.ReadFile("testdata/demo-workspace.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixture demoFixture
	if err := json.Unmarshal(data, &fixture); err != nil {
		t.Fatal(err)
	}
	now, err := time.Parse(time.RFC3339, fixture.Now)
	if err != nil {
		t.Fatal(err)
	}
	lists, packs, devices, interests, err := DemoWorkspace(now)
	if err != nil {
		t.Fatal(err)
	}
	for name, part := range map[string]struct {
		got  func() ([]byte, error)
		want json.RawMessage
	}{
		"lists":     {func() ([]byte, error) { return Encode(lists) }, fixture.Lists},
		"packs":     {func() ([]byte, error) { return EncodePacks(packs) }, fixture.Packs},
		"devices":   {func() ([]byte, error) { return EncodeDevices(devices) }, fixture.Devices},
		"interests": {func() ([]byte, error) { return EncodeInterests(interests) }, fixture.Interests},
	} {
		got, err := part.got()
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		if !reflect.DeepEqual(asValue(t, name, got), asValue(t, name, part.want)) {
			t.Errorf("%s differ from typle-r's:\n got  %s\n want %s", name, got, part.want)
		}
	}
}

// The week starts on Monday 0:00 in Japan, whatever day it is in UTC.
func TestDemoWeekStart(t *testing.T) {
	for now, want := range map[string]string{
		"2026-11-25T03:00:00Z": "2026-11-22T15:00:00.000Z", // Wednesday noon in Japan
		"2026-11-22T14:59:59Z": "2026-11-15T15:00:00.000Z", // Sunday 23:59:59 in Japan
		"2026-11-22T15:00:00Z": "2026-11-22T15:00:00.000Z", // Monday 0:00 in Japan
		"2026-11-23T04:00:00Z": "2026-11-22T15:00:00.000Z", // the cron's time, Monday 13:00 in Japan
	} {
		at, err := time.Parse(time.RFC3339, now)
		if err != nil {
			t.Fatal(err)
		}
		if got := isoDate(float64(weekStart(at))); got != want {
			t.Errorf("weekStart(%s) = %s; want %s", now, got, want)
		}
	}
}

// Every list and pack the demo makes is one a save of it accepts.
func TestDemoWorkspaceIsSaveable(t *testing.T) {
	lists, packs, _, interests, err := DemoWorkspace(time.Date(2026, 11, 28, 4, 0, 0, 0, time.UTC))
	if err != nil {
		t.Fatal(err)
	}
	if len(packs) != 4 || len(lists) < 4 {
		t.Fatalf("%d packs, %d lists", len(packs), len(lists))
	}
	if err := CheckInterests(interests); err != nil {
		t.Fatal(err)
	}
	if err := CheckLimits(lists); err != nil {
		t.Fatal(err)
	}
}
