package web

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
)

// sessionsDown is a database whose sessions cannot be read.
type sessionsDown struct{ Store }

func (sessionsDown) SessionUser(context.Context, string, time.Time) (session.Session, bool, error) {
	return session.Session{}, false, errors.New("down")
}

func savedEmpty() *fakeWorkspaces {
	return &fakeWorkspaces{saved: &store.Saved{Lists: []byte("[]"), Devices: []byte("[]"), Revision: 1}}
}

// A Better Auth session opens the account's data wherever it is read or changed, and no answer sets a cookie (typle-r
// reads the session through auth.api.getSession, whose cookies never reach the answer).
func TestSessionOpens(t *testing.T) {
	h := newHarness(t, savedEmpty(), testBase)
	for name, response := range map[string]int{
		"get": h.get(testOwner).Code,
		"put": h.put(testOwner, payload(testOwner, `"revision":1,"devices":[]`)).Code,
	} {
		if response != http.StatusOK {
			t.Errorf("%s = %d", name, response)
		}
	}
	refused := h.get("")
	expectError(t, refused, http.StatusUnauthorized, "loginRequired")
	if cookie := refused.Header().Get("Set-Cookie"); cookie != "" {
		t.Fatalf("Set-Cookie = %q", cookie)
	}
	// Over HTTPS the cookie is the __Secure- one, and the plain one is no one.
	hs := newHarness(t, savedEmpty(), "https://typle.example")
	if response := hs.get("", func(r *http.Request) { r.AddCookie(hs.cookie(testOwner, true)) }); response.Code != http.StatusOK {
		t.Fatalf("https = %d %s", response.Code, response.Body)
	}
	if response := hs.get("", func(r *http.Request) { r.AddCookie(hs.cookie(testOwner, false)) }); response.Code != http.StatusUnauthorized {
		t.Fatalf("https with the plain cookie = %d", response.Code)
	}
}

// The iPad and Mac apps' bearer tokens are gone from typle-r: an Authorization header neither opens the data nor stands
// in for the cookie's Origin.
func TestAuthorizationIsIgnored(t *testing.T) {
	h := newHarness(t, savedEmpty(), testBase)
	bearer := func(r *http.Request) { r.Header.Set("Authorization", "Bearer x") }
	expectError(t, h.get("", bearer), http.StatusUnauthorized, "loginRequired")
	if response := h.get(testOwner, bearer); response.Code != http.StatusOK {
		t.Fatalf("cookie with a bearer token = %d", response.Code)
	}
	noOrigin := func(r *http.Request) { r.Header.Del("Origin"); bearer(r) }
	expectError(t, h.put(testOwner, payload(testOwner, `"revision":1,"devices":[]`), noOrigin), http.StatusForbidden, "forbiddenRequest")
}

// When the sessions cannot be read, the data is not served: the database is as good as down.
func TestSessionsUnreadable(t *testing.T) {
	h := newHarness(t, sessionsDown{&fakeWorkspaces{}}, testBase)
	expectError(t, h.get(testOwner), http.StatusServiceUnavailable, "databaseUnavailable")
	if len(h.reports) != 1 || h.reports[0] != "session.check" {
		t.Fatalf("reports = %v", h.reports)
	}
}

// Without BETTER_AUTH_SECRET Better Auth does not start in typle-r, and reading the session throws: every request that
// needs the login is a 503 databaseUnavailable, with a cookie or without.
func TestNoSecret(t *testing.T) {
	h := newHarness(t, savedEmpty(), testBase, func(c *Config) { c.Secret = "" })
	expectError(t, h.get(testOwner), http.StatusServiceUnavailable, "databaseUnavailable")
	expectError(t, h.get(""), http.StatusServiceUnavailable, "databaseUnavailable")
	if len(h.reports) != 2 || h.reports[0] != "session.check" {
		t.Fatalf("reports = %v", h.reports)
	}
}

// The shared demo account's sessions work only while its login is on (DEMO_LOGIN=1).
func TestDemoAccount(t *testing.T) {
	off := newHarness(t, savedEmpty(), testBase)
	expectError(t, off.get(demoAccountID), http.StatusUnauthorized, "loginRequired")
	on := newHarness(t, savedEmpty(), testBase, func(c *Config) { c.DemoLogin = true })
	if response := on.get(demoAccountID); response.Code != http.StatusOK {
		t.Fatalf("demo with DEMO_LOGIN = %d", response.Code)
	}
}

// cookieValue: the first cookie of the name, a leading quote dropped with the last character.
func TestCookieValue(t *testing.T) {
	h := newHarness(t, savedEmpty(), testBase)
	name := session.CookieName(false)
	good := h.cookie(testOwner, false).Value
	for header, want := range map[string]int{
		name + "=" + good:                    http.StatusOK,
		"a=b; " + name + "=\"" + good + "\"": http.StatusOK,
		" " + name + " = " + good + " ;x=y":  http.StatusOK,
		name + "=bad; " + name + "=" + good:  http.StatusUnauthorized,
		"__Secure-" + name + "=" + good:      http.StatusUnauthorized,
		"better-auth.session_data=" + good:   http.StatusUnauthorized,
		"":                                   http.StatusUnauthorized,
	} {
		response := h.get("", func(req *http.Request) { req.Header.Set("Cookie", header) })
		if response.Code != want {
			t.Errorf("Cookie %q = %d; want %d", header, response.Code, want)
		}
	}
}

func mustURL(t *testing.T, value string) *url.URL {
	t.Helper()
	parsed, err := url.Parse(value)
	if err != nil {
		t.Fatal(err)
	}
	return parsed
}

// countedSessions counts the session rows read, and knows no session but tokenOf's (fakeStore.SessionUser).
type countedSessions struct {
	Store
	reads int
}

func (c *countedSessions) SessionUser(ctx context.Context, token string, now time.Time) (session.Session, bool, error) {
	c.reads++
	return c.Store.SessionUser(ctx, token, now)
}

// cacheCookies are the session_token cookie of token and a session_data cookie (Better Auth's cookie cache) of a
// session of owner with token, made at made for maxAge.
func cacheCookies(t *testing.T, token, owner string, made time.Time, maxAge time.Duration) func(*http.Request) {
	t.Helper()
	value, err := session.EncodeCache(session.CachePayload{
		Session: session.SessionRow{ID: "s1", Token: token, UserID: owner, ExpiresAt: made.Add(24 * time.Hour), CreatedAt: made, UpdatedAt: made},
		User:    session.UserRow{ID: owner, Name: "Cached", Email: owner + "@users.invalid", EmailVerified: true, CreatedAt: made, UpdatedAt: made},
	}, testSecret, maxAge, made)
	if err != nil {
		t.Fatal(err)
	}
	return func(r *http.Request) {
		r.AddCookie(&http.Cookie{Name: session.CookieName(false), Value: session.Sign(token, testSecret)})
		r.AddCookie(&http.Cookie{Name: "better-auth.session_data", Value: value})
	}
}

// typle-r reads the session through auth.api.getSession with the cookie cache on: a session_data cookie of the same
// token answers until it ends without the session row (a session deleted meanwhile still opens the data), and no cookie
// is set by the answer.
func TestWorkspaceIsServedFromTheCookieCacheUntilItEnds(t *testing.T) {
	made := time.Date(2026, 11, 28, 1, 2, 3, 0, time.UTC)
	now := made
	sessions := &countedSessions{Store: savedEmpty()}
	h := newHarness(t, sessions, testBase, func(c *Config) { c.Now = func() time.Time { return now } })
	cached := cacheCookies(t, "deleted-token", testOwner, made, 3*time.Second)

	response := h.get("", cached)
	if response.Code != http.StatusOK || sessions.reads != 0 {
		t.Fatalf("cached = %d %s, rows read %d", response.Code, response.Body, sessions.reads)
	}
	if cookie := response.Header().Get("Set-Cookie"); cookie != "" {
		t.Fatalf("Set-Cookie = %q", cookie)
	}
	// The records too (the body is refused, but after the login has passed).
	records := httptest.NewRequest(http.MethodPost, "/api/workspace/records", strings.NewReader(payload(testOwner, `"records":"x"`)))
	records.Header.Set("Origin", testBase)
	records.Header.Set("Content-Type", "application/json")
	cached(records)
	answer := httptest.NewRecorder()
	h.handler.ServeHTTP(answer, records)
	if answer.Code != http.StatusBadRequest || sessions.reads != 0 {
		t.Fatalf("records = %d %s, rows read %d", answer.Code, answer.Body, sessions.reads)
	}

	now = made.Add(3 * time.Second)
	if response := h.get("", cached); response.Code != http.StatusOK {
		t.Fatalf("at its last moment = %d", response.Code)
	}
	now = made.Add(3*time.Second + time.Millisecond)
	expectError(t, h.get("", cached), http.StatusUnauthorized, "loginRequired")
	if sessions.reads != 1 {
		t.Fatalf("rows read after the cache ended = %d", sessions.reads)
	}
}

// A cache of another session, or one that does not check out, is not used: the session row is read.
func TestCookieCacheOfAnotherTokenIsIgnored(t *testing.T) {
	made := time.Now()
	sessions := &countedSessions{Store: savedEmpty()}
	h := newHarness(t, sessions, testBase)
	other := cacheCookies(t, "other-token", testOwner, made, time.Minute)
	withToken := func(token string) func(*http.Request) {
		return func(r *http.Request) {
			other(r)
			r.Header.Set("Cookie", strings.Replace(r.Header.Get("Cookie"), session.Sign("other-token", testSecret), session.Sign(token, testSecret), 1))
		}
	}
	expectError(t, h.get("", withToken("deleted-token")), http.StatusUnauthorized, "loginRequired")
	if sessions.reads != 1 {
		t.Fatalf("rows read = %d", sessions.reads)
	}
	// The row of the token the session cookie names is what answers.
	if response := h.get("", withToken(tokenOf(testOwner))); response.Code != http.StatusOK || sessions.reads != 2 {
		t.Fatalf("own row = %d, rows read %d", response.Code, sessions.reads)
	}
	// A cache under another secret is not read either.
	bad := func(r *http.Request) {
		r.AddCookie(h.cookie(testOwner, false))
		r.AddCookie(&http.Cookie{Name: "better-auth.session_data", Value: "e30"})
	}
	if response := h.get("", bad); response.Code != http.StatusOK || sessions.reads != 3 {
		t.Fatalf("bad cache = %d, rows read %d", response.Code, sessions.reads)
	}
	// The session_data cookie alone is no login.
	alone := func(r *http.Request) {
		other(r)
		r.Header.Set("Cookie", r.Header.Get("Cookie")[strings.Index(r.Header.Get("Cookie"), "better-auth.session_data"):])
	}
	expectError(t, h.get("", alone), http.StatusUnauthorized, "loginRequired")
}

// The demo account is refused without DEMO_LOGIN whether the cache or the row answers.
func TestCookieCacheOfTheDemoAccount(t *testing.T) {
	made := time.Now()
	cached := cacheCookies(t, "demo-token", demoAccountID, made, time.Minute)
	expectError(t, newHarness(t, savedEmpty(), testBase).get("", cached), http.StatusUnauthorized, "loginRequired")
	on := newHarness(t, savedEmpty(), testBase, func(c *Config) { c.DemoLogin = true })
	if response := on.get("", cached); response.Code != http.StatusOK {
		t.Fatalf("demo with DEMO_LOGIN = %d", response.Code)
	}
}
