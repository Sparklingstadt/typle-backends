package auth

import (
	"testing"
	"time"
)

type clock struct{ now time.Time }

func (c *clock) at() time.Time { return c.now }

func TestLimiterRules(t *testing.T) {
	c := &clock{time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)}
	l := NewLimiter(c.at)

	// /sign-in/demo: 20 a minute per address.
	for i := 1; i <= 20; i++ {
		if ok, _ := l.Allow("/sign-in/demo", "1.1.1.1"); !ok {
			t.Fatalf("demo request %d refused", i)
		}
	}
	ok, retry := l.Allow("/sign-in/demo", "1.1.1.1")
	if ok || retry != 60 {
		t.Fatalf("21st demo request = %v, %d; want refused, 60", ok, retry)
	}
	// Another address and another path count apart.
	if ok, _ := l.Allow("/sign-in/demo", "2.2.2.2"); !ok {
		t.Fatal("another address refused")
	}
	if ok, _ := l.Allow("/get-session", "1.1.1.1"); !ok {
		t.Fatal("another path refused")
	}
	// A refused request does not extend the window: 59 s later the retry is 1 s, and after 61 s it is allowed.
	c.now = c.now.Add(59 * time.Second)
	if ok, retry := l.Allow("/sign-in/demo", "1.1.1.1"); ok || retry != 1 {
		t.Fatalf("after 59s = %v, %d; want refused, 1", ok, retry)
	}
	c.now = c.now.Add(2 * time.Second)
	if ok, _ := l.Allow("/sign-in/demo", "1.1.1.1"); !ok {
		t.Fatal("61 s later is refused")
	}
}

func TestLimiterDefaultsAndSpecialRules(t *testing.T) {
	c := &clock{time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)}
	l := NewLimiter(c.at)
	count := func(path string, n int) (allowed int) {
		for i := 0; i < n; i++ {
			if ok, _ := l.Allow(path, "9.9.9.9"); ok {
				allowed++
			}
		}
		return allowed
	}
	if got := count("/get-session", 1010); got != 1000 {
		t.Fatalf("/get-session allowed %d, want 1000", got)
	}
	if got := count("/sign-in/local", 10); got != 3 {
		t.Fatalf("/sign-in/local allowed %d, want 3", got)
	}
	if got := count("/sign-in/social", 150); got != 100 {
		t.Fatalf("/sign-in/social allowed %d, want 100", got)
	}
	if got := count("/sign-out", 150); got != 100 {
		t.Fatalf("/sign-out allowed %d, want 100", got)
	}
	// The default window is 10 s.
	c.now = c.now.Add(10 * time.Second)
	if ok, _ := l.Allow("/sign-out", "9.9.9.9"); !ok {
		t.Fatal("/sign-out refused after its window")
	}
	// The email login's paths have a ceiling of their own instead of Better Auth's 3 in a minute or in 10 s.
	for _, path := range []string{"/sign-in/email", "/sign-up/email", "/send-verification-email", "/confirm-email", "/request-password-reset", "/reset-password", "/change-password"} {
		if got := count(path, 40); got != 30 {
			t.Fatalf("%s allowed %d, want 30", path, got)
		}
	}
	// A path of the 60 s rule that Better Auth has, though no route answers it.
	if got := count("/forget-password", 5); got != 3 {
		t.Fatalf("/forget-password allowed %d, want 3", got)
	}
}

// Without an address the path has one shared bucket.
func TestLimiterSharesABucketWithoutAnAddress(t *testing.T) {
	c := &clock{time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)}
	l := NewLimiter(c.at)
	for i := 0; i < 3; i++ {
		l.Allow("/sign-in/local", "")
	}
	if ok, _ := l.Allow("/sign-in/local", ""); ok {
		t.Fatal("the shared bucket was not shared")
	}
	if ok, _ := l.Allow("/sign-in/local", "3.3.3.3"); !ok {
		t.Fatal("an address was counted with the shared bucket")
	}
}

func TestClientIP(t *testing.T) {
	for header, want := range map[string]string{
		"203.0.113.9":           "203.0.113.9",
		" 203.0.113.9 ":         "203.0.113.9",
		"::ffff:203.0.113.9":    "203.0.113.9",
		"2001:DB8::1":           "2001:0db8:0000:0000:0000:0000:0000:0000",
		"":                      "",
		"not an address":        "",
		"203.0.113.9, 10.0.0.1": "", // More than one: no trusted proxies, so none is trusted.
		"10.0.0.1,":             "10.0.0.1",
	} {
		if got := ClientIP(header); got != want {
			t.Errorf("ClientIP(%q) = %q, want %q", header, got, want)
		}
	}
}
