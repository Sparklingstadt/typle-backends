package web

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestSignOutDeletesTheRowAndLeavesTheReloginCookie(t *testing.T) {
	rows := rowsOf("token", time.Hour)
	h := authHarness(t, rows)
	response := h.authRequest(http.MethodPost, "sign-out", signedToken("token"))
	if response.Code != http.StatusOK || response.Body.String() != `{"success":true}` || response.Header().Get("Content-Type") != "application/json" {
		t.Fatalf("response = %d %q %v", response.Code, response.Body, response.Header())
	}
	if len(rows.deleted) != 1 || rows.deleted[0] != "token" {
		t.Fatalf("deleted = %v", rows.deleted)
	}
	expectRemoved(t, response, tokenCookie)
	expectRemoved(t, response, dataCookie)
	expectRemoved(t, response, dontCookie)
	got := setCookies(response, "typle-sid-relogin")
	if len(got) != 1 || got[0] != "typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax" {
		t.Fatalf("relogin = %q", got)
	}
}

func TestSignOutFromAnotherOriginIsRefused(t *testing.T) {
	for name, change := range map[string]func(*http.Request){
		"another origin":        func(r *http.Request) { r.Header.Set("Origin", "https://evil.example") },
		"another port":          func(r *http.Request) { r.Header.Set("Origin", "http://localhost:3001") },
		"another referer":       func(r *http.Request) { r.Header.Del("Origin"); r.Header.Set("Referer", "https://evil.example/x") },
		"a path, not an origin": func(r *http.Request) { r.Header.Set("Origin", "/signin") },
	} {
		rows := rowsOf("token", time.Hour)
		h := authHarness(t, rows)
		response := h.authRequest(http.MethodPost, "sign-out", signedToken("token"), change)
		if response.Code != http.StatusForbidden || response.Body.String() != `{"message":"Invalid origin","code":"INVALID_ORIGIN"}` {
			t.Errorf("%s: response = %d %q", name, response.Code, response.Body)
		}
		if len(rows.deleted) != 0 || len(rows.sessions) != 1 || len(response.Header().Values("Set-Cookie")) != 0 {
			t.Errorf("%s: deleted = %v, cookies %q", name, rows.deleted, response.Header().Values("Set-Cookie"))
		}
	}
}

// Better Auth reads the Referer when there is no Origin, and checks neither without a Cookie header.
func TestSignOutOriginRules(t *testing.T) {
	h := authHarness(t, rowsOf("token", time.Hour))
	missing := h.authRequest(http.MethodPost, "sign-out", signedToken("token"), func(r *http.Request) { r.Header.Del("Origin") })
	if missing.Code != http.StatusForbidden || missing.Body.String() != `{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}` {
		t.Fatalf("no origin = %d %q", missing.Code, missing.Body)
	}
	null := h.authRequest(http.MethodPost, "sign-out", signedToken("token"), func(r *http.Request) { r.Header.Set("Origin", "null") })
	if null.Code != http.StatusForbidden || null.Body.String() != `{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}` {
		t.Fatalf("null origin = %d %q", null.Code, null.Body)
	}
	referer := h.authRequest(http.MethodPost, "sign-out", signedToken("token"), func(r *http.Request) {
		r.Header.Del("Origin")
		r.Header.Set("Referer", testBase+"/settings?x=1")
	})
	if referer.Code != http.StatusOK {
		t.Fatalf("referer = %d %q", referer.Code, referer.Body)
	}
	// An Origin of the same site written otherwise (case, default port) is the same origin.
	h = authHarness(t, rowsOf("token", time.Hour))
	if same := h.authRequest(http.MethodPost, "sign-out", signedToken("token"), func(r *http.Request) { r.Header.Set("Origin", "HTTP://LOCALHOST:3000") }); same.Code != http.StatusOK {
		t.Fatalf("same origin = %d %q", same.Code, same.Body)
	}
	// "null" from a same-origin page is the request's own origin (Sec-Fetch-Site), which is the app's here.
	h = authHarness(t, rowsOf("token", time.Hour))
	inferred := h.authRequest(http.MethodPost, "sign-out", signedToken("token"), func(r *http.Request) {
		r.Header.Set("Origin", "null")
		r.Header.Set("Sec-Fetch-Site", "same-origin")
		r.Host = "localhost:3000"
	})
	if inferred.Code != http.StatusOK {
		t.Fatalf("inferred = %d %q", inferred.Code, inferred.Body)
	}
}

func TestSignOutWithoutASessionStillAnswers(t *testing.T) {
	rows := rowsOf("token", time.Hour)
	h := authHarness(t, rows)
	// No Cookie header: no origin is looked at.
	response := h.authRequest(http.MethodPost, "sign-out", nil, func(r *http.Request) { r.Header.Del("Origin") })
	if response.Code != http.StatusOK || response.Body.String() != `{"success":true}` {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	expectRemoved(t, response, tokenCookie)
	if len(setCookies(response, "typle-sid-relogin")) != 1 || len(rows.deleted) != 0 {
		t.Fatalf("cookies %q, deleted %v", response.Header().Values("Set-Cookie"), rows.deleted)
	}
	// A cookie that does not check out deletes nothing.
	forged := h.authRequest(http.MethodPost, "sign-out", map[string]string{tokenCookie: "token.xxxx"})
	if forged.Code != http.StatusOK || len(rows.deleted) != 0 {
		t.Fatalf("forged = %d, deleted %v", forged.Code, rows.deleted)
	}
}

// A database that cannot delete the row does not stop the sign-out: the cookies go, and the failure is recorded.
func TestSignOutGoesOnWhenTheDatabaseFails(t *testing.T) {
	rows := rowsOf("token", time.Hour)
	rows.deleteErr = errors.New("down")
	h := authHarness(t, rows)
	response := h.authRequest(http.MethodPost, "sign-out", signedToken("token"))
	if response.Code != http.StatusOK || response.Body.String() != `{"success":true}` {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	expectRemoved(t, response, tokenCookie)
	if len(h.reports) != 1 || h.reports[0] != "auth.sign-out" {
		t.Fatalf("reports = %v", h.reports)
	}
}

func TestSignOutOverHTTPSKeepsTheReloginCookieSecure(t *testing.T) {
	h := newHarness(t, rowsOf("token", time.Hour), "https://typle.example")
	r := httptest.NewRequest(http.MethodPost, "/api/auth/sign-out", nil)
	r.Header.Set("Origin", "https://typle.example")
	response := httptest.NewRecorder()
	h.handler.ServeHTTP(response, r)
	got := setCookies(response, "typle-sid-relogin")
	if len(got) != 1 || got[0] != "typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; Secure; SameSite=Lax" {
		t.Fatalf("relogin = %q", got)
	}
}
