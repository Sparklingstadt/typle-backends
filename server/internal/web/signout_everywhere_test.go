package web

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

const signOutEverywhere = "/api/account/signout-everywhere"

// signOutRequest is a POST of the app's own origin signed in as owner, unless the test changes it.
func (h *harness) signOutRequest(owner string, change ...func(*http.Request)) *httptest.ResponseRecorder {
	r := httptest.NewRequest(http.MethodPost, signOutEverywhere, nil)
	r.Header.Set("Origin", testBase)
	if owner != "" {
		r.AddCookie(h.cookie(owner, false))
	}
	for _, f := range change {
		f(r)
	}
	response := httptest.NewRecorder()
	h.handler.ServeHTTP(response, r)
	return response
}

func TestSignOutEverywhereDeletesEveryRow(t *testing.T) {
	s, owner := realStore(t)
	// A second device's session of the same account, and another account's, which stays.
	other, err := s.CreateSession(t.Context(), owner, time.Now().Add(time.Hour), "", "")
	if err != nil {
		t.Fatal(err)
	}
	bystander := realAccount(t)
	h := newHarness(t, s, testBase)

	response := h.signOutRequest(owner)
	if response.Code != http.StatusNoContent || response.Body.Len() != 0 {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	expectPrivate(t, response)
	for _, token := range []string{tokenOf(owner), other.Token} {
		if _, _, found, err := s.FindSession(t.Context(), token); err != nil || found {
			t.Fatalf("session %s: found = %v, %v", token, found, err)
		}
	}
	if _, _, found, err := s.FindSession(t.Context(), tokenOf(bystander)); err != nil || !found {
		t.Fatalf("another account's session: found = %v, %v", found, err)
	}
	cookies := response.Header().Values("Set-Cookie")
	want := []string{
		"better-auth.session_token=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
		"better-auth.session_data=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
		"typle-sid-relogin=1; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000",
	}
	if strings.Join(cookies, "\n") != strings.Join(want, "\n") {
		t.Fatalf("Set-Cookie = %q; want %q", cookies, want)
	}
}

func TestSignOutEverywhereOverHTTPSIsSecure(t *testing.T) {
	h := newHarness(t, fakeStore{}, "https://typle.example")
	response := h.signOutRequest("", func(r *http.Request) {
		r.Header.Set("Origin", "https://typle.example")
		r.AddCookie(h.cookie(testOwner, true))
	})
	if response.Code != http.StatusNoContent {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	want := []string{
		"__Secure-better-auth.session_token=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
		"__Secure-better-auth.session_data=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
		"typle-sid-relogin=1; Path=/; HttpOnly; SameSite=Lax; Secure; Max-Age=2592000",
	}
	if got := response.Header().Values("Set-Cookie"); strings.Join(got, "\n") != strings.Join(want, "\n") {
		t.Fatalf("Set-Cookie = %q; want %q", got, want)
	}
}

func TestSignOutEverywhereRefusals(t *testing.T) {
	demo := func(c *Config) { c.DemoLogin = true }

	// No login settings.
	h := newHarness(t, fakeStore{}, testBase, func(c *Config) { c.BaseURL = nil })
	expectError(t, h.signOutRequest(testOwner), http.StatusServiceUnavailable, "authUnavailable")

	// Only POST.
	h = newHarness(t, fakeStore{}, testBase)
	response := h.signOutRequest(testOwner, func(r *http.Request) { r.Method = http.MethodGet })
	expectError(t, response, http.StatusMethodNotAllowed, "methodNotAllowed")
	if response.Header().Get("Allow") != "POST" {
		t.Fatalf("Allow = %q", response.Header().Get("Allow"))
	}

	// The app's own Origin, not the Referer, and none at all.
	for name, change := range map[string]func(*http.Request){
		"no origin":      func(r *http.Request) { r.Header.Del("Origin") },
		"only a referer": func(r *http.Request) { r.Header.Del("Origin"); r.Header.Set("Referer", testBase+"/settings") },
		"another origin": func(r *http.Request) { r.Header.Set("Origin", "https://evil.example") },
	} {
		response := h.signOutRequest(testOwner, change)
		expectError(t, response, http.StatusForbidden, "forbiddenRequest")
		if len(response.Header().Values("Set-Cookie")) != 0 {
			t.Errorf("%s: Set-Cookie = %q", name, response.Header().Values("Set-Cookie"))
		}
	}

	// No session cookie, or one that checks out but has no row, even with a cookie cache of it: the row is read.
	expectError(t, h.signOutRequest(""), http.StatusUnauthorized, "loginRequired")
	cached := cacheCookies(t, "deleted-token", testOwner, time.Now(), time.Hour)
	response = h.signOutRequest("", cached)
	expectError(t, response, http.StatusUnauthorized, "loginRequired")
	if len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("Set-Cookie = %q", response.Header().Values("Set-Cookie"))
	}

	// The shared demo account stays signed in for the others.
	h = newHarness(t, fakeStore{}, testBase, demo)
	expectError(t, h.signOutRequest(demoAccountID), http.StatusForbidden, "demoAccount")
	// And without DEMO_LOGIN its session is none.
	h = newHarness(t, fakeStore{}, testBase)
	expectError(t, h.signOutRequest(demoAccountID), http.StatusUnauthorized, "loginRequired")
}

// A database that cannot delete keeps the cookies, so that the user can try again; the failure is recorded.
func TestSignOutEverywhereWhenTheDatabaseFails(t *testing.T) {
	h := newHarness(t, &revokeFails{}, testBase)
	response := h.signOutRequest(testOwner)
	expectError(t, response, http.StatusServiceUnavailable, "databaseUnavailable")
	if len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("Set-Cookie = %q", response.Header().Values("Set-Cookie"))
	}
	if len(h.reports) != 1 || h.reports[0] != "session.revoke" {
		t.Fatalf("reports = %v", h.reports)
	}
}

// revokeFails is a database that reads the session and cannot delete the user's sessions.
type revokeFails struct{ fakeStore }

func (revokeFails) DeleteUserSessions(_ context.Context, _ string) error { return errors.New("down") }
