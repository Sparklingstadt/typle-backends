package mail

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"reflect"
	"testing"

	"github.com/sparklingstadt/typle-backends/server/internal/workspace"
)

const repository = "../../../"

func readFixture(t *testing.T, name string, to any) {
	t.Helper()
	data, err := os.ReadFile(repository + "tests/generated/" + name)
	if err == nil {
		err = json.Unmarshal(data, to)
	}
	if err != nil {
		t.Fatal(err)
	}
}

func TestMessagesMatchTheCopy(t *testing.T) {
	for _, locale := range Locales {
		for _, name := range []string{"format", "mail", "weeklyReport"} {
			embedded, err := messages.ReadFile("messages/" + locale + "/" + name + ".json")
			if err != nil {
				t.Fatal(err)
			}
			copied, err := os.ReadFile(repository + "src/messages/" + locale + "/" + name + ".json")
			if err != nil || !bytes.Equal(embedded, copied) {
				t.Errorf("%s/%s.json differs from src/messages (scripts/sync-from-typle-r.sh): %v", locale, name, err)
			}
		}
	}
}

func TestLoginMailsMatchTypleR(t *testing.T) {
	var fixture struct {
		MailLocale []struct {
			Input  *string
			Output string
		}
		Mails map[string]json.RawMessage
	}
	readFixture(t, "email-login.json", &fixture)
	for _, item := range fixture.MailLocale {
		cookies := ""
		if item.Input != nil {
			cookies = *item.Input
		}
		if got := LocaleOf(cookies); got != item.Output {
			t.Errorf("LocaleOf(%q) = %s, want %s", cookies, got, item.Output)
		}
	}
	var link string
	if err := json.Unmarshal(fixture.Mails["link"], &link); err != nil {
		t.Fatal(err)
	}
	for _, locale := range Locales {
		var want struct{ Verify, Reset, Registered Mail }
		if err := json.Unmarshal(fixture.Mails[locale], &want); err != nil {
			t.Fatal(err)
		}
		if got := Verify(locale, link); !reflect.DeepEqual(got, want.Verify) {
			t.Errorf("%s: Verify = %+v", locale, got)
		}
		if got := Reset(locale, link); !reflect.DeepEqual(got, want.Reset) {
			t.Errorf("%s: Reset = %+v", locale, got)
		}
		if got := Registered(locale, link); !reflect.DeepEqual(got, want.Registered) {
			t.Errorf("%s: Registered = %+v", locale, got)
		}
	}
}

func TestWeeklyMailsMatchTypleR(t *testing.T) {
	var fixture struct {
		Links ReportLinks
		Mails []struct {
			Report *workspace.WeeklyReport
			Mails  map[string]Mail
		}
	}
	readFixture(t, "weekly-report.json", &fixture)
	for _, item := range fixture.Mails {
		for _, locale := range Locales {
			want, got := item.Mails[locale], Weekly(item.Report, locale, fixture.Links)
			if got.Subject != want.Subject || got.Text != want.Text {
				t.Errorf("%s %s:\n got %q\n%q\nwant %q\n%q", item.Report.Week, locale, got.Subject, got.Text, want.Subject, want.Text)
			}
			if want.HTML != "" && (got.HTML != want.HTML || !reflect.DeepEqual(got.Headers, want.Headers)) {
				t.Errorf("%s %s: HTML or headers differ:\n got %q\nwant %q", item.Report.Week, locale, got.HTML, want.HTML)
			}
		}
	}
}

func TestSend(t *testing.T) {
	status, body, authorization := http.StatusOK, "", ""
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		body, authorization = string(data), r.Header.Get("Authorization")
		w.WriteHeader(status)
	}))
	defer server.Close()
	sender := Sender{Key: "key", From: "Typle <a@example.test>", URL: server.URL}
	if err := sender.Send(context.Background(), "b@example.test", Mail{Subject: "S", Text: "a & b"}); err != nil {
		t.Fatal(err)
	}
	if want := `{"from":"Typle <a@example.test>","to":["b@example.test"],"subject":"S","text":"a & b"}` + "\n"; body != want || authorization != "Bearer key" {
		t.Fatalf("sent %q with %q", body, authorization)
	}
	status = http.StatusTooManyRequests
	var refused *Refused
	if err := sender.Send(context.Background(), "b@example.test", Mail{}); !errors.As(err, &refused) || refused.Status != status {
		t.Fatalf("error = %v", err)
	}
	server.Close()
	if err := sender.Send(context.Background(), "b@example.test", Mail{}); err == nil || errors.As(err, new(*Refused)) {
		t.Fatalf("error of a server that is down = %v", err)
	}
}
