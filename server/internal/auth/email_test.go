package auth

import (
	"encoding/json"
	"os"
	"regexp"
	"testing"
	"time"
)

type pair[In, Out any] struct {
	Input  In
	Output Out
}

// What typle-r's own functions answer (scripts/make-email-fixtures.cjs).
func TestEmailLoginMatchesTypleR(t *testing.T) {
	data, err := os.ReadFile("../../../tests/generated/email-login.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixture struct {
		RealEmail       []pair[string, *string]
		PasswordProblem []pair[string, bool]
		ReturnPath      []pair[string, string]
		ClientIP        []pair[*string, string] `json:"clientIp"`
		Token           struct {
			Secret, Email, UserID, Token string
			IssuedAt                     int64
		}
	}
	if err := json.Unmarshal(data, &fixture); err != nil || len(fixture.RealEmail) == 0 {
		t.Fatalf("fixture: %v", err)
	}
	text := func(s *string) string {
		if s == nil {
			return ""
		}
		return *s
	}
	for _, item := range fixture.RealEmail {
		if got := RealEmail(item.Input); got != text(item.Output) {
			t.Errorf("RealEmail(%q) = %q, want %q", item.Input, got, text(item.Output))
		}
	}
	for _, item := range fixture.PasswordProblem {
		if got := PasswordProblem(item.Input); got != item.Output {
			t.Errorf("PasswordProblem(%q) = %v", item.Input, got)
		}
	}
	for _, item := range fixture.ReturnPath {
		if got := ReturnPath(item.Input); got != item.Output {
			t.Errorf("ReturnPath(%q) = %q, want %q", item.Input, got, item.Output)
		}
	}
	for _, item := range fixture.ClientIP {
		if got := LimitIP(text(item.Input)); got != item.Output {
			t.Errorf("LimitIP(%q) = %q, want %q", text(item.Input), got, item.Output)
		}
	}

	want, issued := fixture.Token, time.Unix(fixture.Token.IssuedAt, 0)
	if got := ConfirmToken(want.Secret, want.Email, want.UserID, issued); got != want.Token {
		t.Errorf("ConfirmToken = %s, want %s", got, want.Token)
	}
	if email, id, ok := ReadConfirmToken(want.Token, want.Secret, issued.Add(ConfirmLifetime-time.Second)); !ok || email != want.Email || id != want.UserID {
		t.Errorf("ReadConfirmToken = %q, %q, %v", email, id, ok)
	}
	for name, read := range map[string]func() (string, string, bool){
		"ended": func() (string, string, bool) {
			return ReadConfirmToken(want.Token, want.Secret, issued.Add(ConfirmLifetime))
		},
		"another secret": func() (string, string, bool) { return ReadConfirmToken(want.Token, "another", issued) },
		"no JWT":         func() (string, string, bool) { return ReadConfirmToken("broken", want.Secret, issued) },
	} {
		if _, _, ok := read(); ok {
			t.Errorf("%s: read", name)
		}
	}
}

func TestNewEmailAccountID(t *testing.T) {
	id := NewEmailAccountID()
	if !regexp.MustCompile(`^email:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`).MatchString(id) || id == NewEmailAccountID() {
		t.Fatalf("id = %s", id)
	}
}

func TestDailyLimits(t *testing.T) {
	now := time.Date(2026, 12, 31, 23, 59, 0, 0, time.FixedZone("", -3600))
	if got := MailDaily("", now); got.Key != "mail:global:2027-01-01" || got.Max != 80 || got.Reserve != 0 {
		t.Errorf("MailDaily = %+v", got)
	}
	if got := WeeklyDaily("e2e", now); got.Key != "mail:global:e2e:2027-01-01" || got.Reserve != 30 {
		t.Errorf("WeeklyDaily = %+v", got)
	}
}
