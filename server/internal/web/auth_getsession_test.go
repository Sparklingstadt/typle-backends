package web

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// authNow is the clock of the tests of /api/auth.
var authNow = time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)

// rowStore is a database of session rows, as store.Store.FindSession and DeleteSession answer them.
type rowStore struct {
	fakeStore
	sessions  map[string]rowOfSession
	findErr   error
	deleteErr error
	deleted   []string
}

type rowOfSession struct {
	session session.SessionRow
	user    session.UserRow
}

func (r *rowStore) FindSession(_ context.Context, token string) (session.SessionRow, session.UserRow, bool, error) {
	if r.findErr != nil {
		return session.SessionRow{}, session.UserRow{}, false, r.findErr
	}
	found, ok := r.sessions[token]
	return found.session, found.user, ok, nil
}

func (r *rowStore) DeleteSession(_ context.Context, token string) error {
	if r.deleteErr != nil {
		return r.deleteErr
	}
	r.deleted = append(r.deleted, token)
	delete(r.sessions, token)
	return nil
}

// rowsOf is a store with one session of a user named Alice, which ends after expires (a duration from authNow).
func rowsOf(token string, expires time.Duration) *rowStore {
	agent := "Mozilla/5.0"
	ip := ""
	return &rowStore{sessions: map[string]rowOfSession{token: {
		session: session.SessionRow{ID: "session-id", Token: token, UserID: "github:1", ExpiresAt: authNow.Add(expires),
			CreatedAt: authNow.Add(-time.Hour), UpdatedAt: authNow.Add(-time.Hour), IPAddress: &ip, UserAgent: &agent},
		user: session.UserRow{ID: "github:1", Name: "Alice", Email: "github:1@users.invalid", EmailVerified: true,
			CreatedAt: authNow.Add(-24 * time.Hour), UpdatedAt: authNow.Add(-24 * time.Hour)},
	}}}
}

func authHarness(t *testing.T, s Store, change ...func(*Config)) *harness {
	t.Helper()
	return newHarness(t, s, testBase, append([]func(*Config){func(c *Config) { c.Now = func() time.Time { return authNow } }}, change...)...)
}

// authRequest is a request to /api/auth with these cookies; a POST comes from the app's own origin.
func (h *harness) authRequest(method, path string, cookies map[string]string, change ...func(*http.Request)) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, "/api/auth/"+path, nil)
	if method == http.MethodPost {
		r.Header.Set("Origin", testBase)
	}
	for name, value := range cookies {
		r.AddCookie(&http.Cookie{Name: name, Value: value})
	}
	for _, f := range change {
		f(r)
	}
	response := httptest.NewRecorder()
	h.handler.ServeHTTP(response, r)
	return response
}

const (
	tokenCookie = "better-auth.session_token"
	dataCookie  = "better-auth.session_data"
	dontCookie  = "better-auth.dont_remember"
)

func signedToken(token string) map[string]string {
	return map[string]string{tokenCookie: session.Sign(token, testSecret)}
}

// setCookies are the Set-Cookie values of response with this cookie's name.
func setCookies(response *httptest.ResponseRecorder, name string) []string {
	var found []string
	for _, v := range response.Header().Values("Set-Cookie") {
		if strings.HasPrefix(v, name+"=") {
			found = append(found, v)
		}
	}
	return found
}

func expectRemoved(t *testing.T, response *httptest.ResponseRecorder, name string) {
	t.Helper()
	found := setCookies(response, name)
	if len(found) == 0 || !strings.HasPrefix(found[len(found)-1], name+"=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax") {
		t.Fatalf("Set-Cookie %s = %q (all: %q)", name, found, response.Header().Values("Set-Cookie"))
	}
}

func expectNoStore(t *testing.T, response *httptest.ResponseRecorder) {
	t.Helper()
	if response.Header().Get("Cache-Control") != "no-store" || response.Header().Get("Pragma") != "no-cache" ||
		response.Header().Get("Content-Type") != "application/json" {
		t.Fatalf("headers = %v", response.Header())
	}
}

type sessionAnswer struct {
	Session struct {
		ID, Token, UserID string
		ExpiresAt         string
	}
	User struct {
		ID, Name, Email string
		EmailVerified   bool
		Image           *string
	}
}

func answerOf(t *testing.T, response *httptest.ResponseRecorder) sessionAnswer {
	t.Helper()
	var answer sessionAnswer
	if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &answer) != nil {
		t.Fatalf("response = %d %s", response.Code, response.Body)
	}
	return answer
}

func TestGetSessionWithoutCookieIsNull(t *testing.T) {
	h := authHarness(t, rowsOf("token", time.Hour))
	response := h.authRequest(http.MethodGet, "get-session", nil)
	if response.Code != http.StatusOK || response.Body.String() != "null" {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	expectNoStore(t, response)
	if len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("Set-Cookie = %q", response.Header().Values("Set-Cookie"))
	}
	// A cookie whose signature does not check out is none.
	forged := h.authRequest(http.MethodGet, "get-session", map[string]string{tokenCookie: session.Sign("token", "another secret")})
	if forged.Body.String() != "null" || len(forged.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("forged = %d %q %q", forged.Code, forged.Body, forged.Header().Values("Set-Cookie"))
	}
	// Only GET answers.
	if post := h.authRequest(http.MethodPost, "get-session", nil); post.Code != http.StatusNotFound {
		t.Fatalf("POST = %d", post.Code)
	}
}

func TestGetSessionReadsTheRowAndSetsTheCache(t *testing.T) {
	h := authHarness(t, rowsOf("token", time.Hour))
	response := h.authRequest(http.MethodGet, "get-session", signedToken("token"))
	answer := answerOf(t, response)
	if answer.User.ID != "github:1" || answer.User.Name != "Alice" || answer.Session.Token != "token" || answer.Session.ID != "session-id" ||
		answer.Session.ExpiresAt != "2026-11-28T13:00:00.000Z" {
		t.Fatalf("answer = %+v", answer)
	}
	// The members are in the order the adapter gives them.
	const wantOrder = `{"session":{"expiresAt":"2026-11-28T13:00:00.000Z","token":"token","createdAt":"2026-11-28T11:00:00.000Z",` +
		`"updatedAt":"2026-11-28T11:00:00.000Z","ipAddress":"","userAgent":"Mozilla/5.0","userId":"github:1","id":"session-id"},` +
		`"user":{"name":"Alice","email":"github:1@users.invalid","emailVerified":true,"image":null,` +
		`"createdAt":"2026-11-27T12:00:00.000Z","updatedAt":"2026-11-27T12:00:00.000Z","id":"github:1"}}`
	if response.Body.String() != wantOrder {
		t.Fatalf("body = %s", response.Body)
	}
	expectNoStore(t, response)
	cached := setCookies(response, dataCookie)
	if len(cached) != 1 || !strings.Contains(cached[0], "; Max-Age=300; Path=/; HttpOnly; SameSite=Lax") {
		t.Fatalf("session_data = %q", cached)
	}
	value, _, _ := strings.Cut(strings.TrimPrefix(cached[0], dataCookie+"="), ";")
	payload, ok := session.DecodeCache(value, testSecret, authNow)
	if !ok || payload.Session.Token != "token" || payload.User.ID != "github:1" {
		t.Fatalf("cache = %+v, %v", payload, ok)
	}
	// The session is not extended: no session_token is set.
	if len(setCookies(response, tokenCookie)) != 0 {
		t.Fatalf("Set-Cookie = %q", response.Header().Values("Set-Cookie"))
	}
}

func TestGetSessionIsServedFromTheCache(t *testing.T) {
	rows := rowsOf("token", time.Hour)
	h := authHarness(t, rows)
	first := h.authRequest(http.MethodGet, "get-session", signedToken("token"))
	cached, _, _ := strings.Cut(strings.TrimPrefix(setCookies(first, dataCookie)[0], dataCookie+"="), ";")

	delete(rows.sessions, "token")
	cookies := signedToken("token")
	cookies[dataCookie] = cached
	response := h.authRequest(http.MethodGet, "get-session", cookies)
	if answer := answerOf(t, response); answer.User.ID != "github:1" || answer.Session.Token != "token" {
		t.Fatalf("answer = %+v", answer)
	}
	if len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("Set-Cookie = %q", response.Header().Values("Set-Cookie"))
	}
	expectNoStore(t, response)

	// Without the row and without the cache, the session is gone.
	if gone := h.authRequest(http.MethodGet, "get-session", signedToken("token")); gone.Body.String() != "null" {
		t.Fatalf("without the cache = %s", gone.Body)
	}
	// The cache of another session is not used: it is removed and the row is read.
	other := signedToken("another")
	other[dataCookie] = cached
	mismatch := h.authRequest(http.MethodGet, "get-session", other)
	if mismatch.Body.String() != "null" {
		t.Fatalf("cache of another session = %s", mismatch.Body)
	}
	expectRemoved(t, mismatch, dataCookie)
}

func TestGetSessionOfAnExpiredRowIsNullAndRemovesIt(t *testing.T) {
	rows := rowsOf("token", -time.Minute)
	h := authHarness(t, rows)
	response := h.authRequest(http.MethodGet, "get-session", signedToken("token"))
	if response.Code != http.StatusOK || response.Body.String() != "null" {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	expectNoStore(t, response)
	expectRemoved(t, response, tokenCookie)
	expectRemoved(t, response, dataCookie)
	expectRemoved(t, response, dontCookie)
	if len(rows.deleted) != 1 || rows.deleted[0] != "token" || len(rows.sessions) != 0 {
		t.Fatalf("deleted = %v", rows.deleted)
	}
	// A row that is not there is removed from the cookies only.
	unknown := h.authRequest(http.MethodGet, "get-session", signedToken("nobody"))
	if unknown.Body.String() != "null" {
		t.Fatalf("unknown = %s", unknown.Body)
	}
	expectRemoved(t, unknown, tokenCookie)
	if len(rows.deleted) != 1 {
		t.Fatalf("deleted = %v", rows.deleted)
	}
}

func TestGetSessionWithATamperedCacheReadsTheRow(t *testing.T) {
	h := authHarness(t, rowsOf("token", time.Hour))
	cookies := signedToken("token")
	cookies[dataCookie] = "eyJzZXNzaW9uIjp7fSwiZXhwaXJlc0F0IjoxLCJzaWduYXR1cmUiOiJ4In0"
	response := h.authRequest(http.MethodGet, "get-session", cookies)
	if answer := answerOf(t, response); answer.User.Name != "Alice" {
		t.Fatalf("answer = %+v", answer)
	}
	// The cache that does not check out is removed, and the row's replaces it.
	found := setCookies(response, dataCookie)
	if len(found) != 2 || !strings.HasPrefix(found[0], dataCookie+"=; Max-Age=0;") || !strings.Contains(found[1], "Max-Age=300") {
		t.Fatalf("session_data = %q", found)
	}
}

func TestGetSessionRememberingNothingSetsNoCache(t *testing.T) {
	h := authHarness(t, rowsOf("token", time.Hour))
	cookies := signedToken("token")
	cookies[dontCookie] = session.Sign("true", testSecret)
	response := h.authRequest(http.MethodGet, "get-session", cookies)
	if answer := answerOf(t, response); answer.User.ID != "github:1" || len(setCookies(response, dataCookie)) != 0 {
		t.Fatalf("answer = %+v, cookies %q", answer, response.Header().Values("Set-Cookie"))
	}
	// disableRefresh answers from the row without a new cache.
	fresh := h.authRequest(http.MethodGet, "get-session?disableRefresh=true", signedToken("token"))
	if answerOf(t, fresh); len(setCookies(fresh, dataCookie)) != 0 {
		t.Fatalf("Set-Cookie = %q", fresh.Header().Values("Set-Cookie"))
	}
}

func TestGetSessionWhenTheDatabaseIsDown(t *testing.T) {
	rows := rowsOf("token", time.Hour)
	rows.findErr = errors.New("down")
	h := authHarness(t, rows)
	response := h.authRequest(http.MethodGet, "get-session", signedToken("token"))
	if response.Code != http.StatusInternalServerError || response.Body.String() != `{"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}` {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	expectNoStore(t, response)
	if len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("Set-Cookie = %q", response.Header().Values("Set-Cookie"))
	}
	if len(h.reports) != 1 || h.reports[0] != "auth.get-session" {
		t.Fatalf("reports = %v", h.reports)
	}
}

// Better Auth's get-session does not refuse the demo account; only the data's routes do (signedIn).
func TestGetSessionAnswersTheDemoAccountWithoutDemoLogin(t *testing.T) {
	rows := rowsOf("token", time.Hour)
	found := rows.sessions["token"]
	found.user.ID = demoAccountID
	rows.sessions["token"] = found
	h := authHarness(t, rows)
	if answer := answerOf(t, h.authRequest(http.MethodGet, "get-session", signedToken("token"))); answer.User.ID != demoAccountID {
		t.Fatalf("answer = %+v", answer)
	}
}

func TestGetSessionOverHTTPSUsesTheSecureCookies(t *testing.T) {
	h := newHarness(t, rowsOf("token", time.Hour), "https://typle.example", func(c *Config) { c.Now = func() time.Time { return authNow } })
	r := httptest.NewRequest(http.MethodGet, "/api/auth/get-session", nil)
	r.AddCookie(&http.Cookie{Name: "__Secure-better-auth.session_token", Value: session.Sign("token", testSecret)})
	response := httptest.NewRecorder()
	h.handler.ServeHTTP(response, r)
	answerOf(t, response)
	found := setCookies(response, "__Secure-better-auth.session_data")
	if len(found) != 1 || !strings.Contains(found[0], "; Max-Age=300; Path=/; HttpOnly; Secure; SameSite=Lax") {
		t.Fatalf("session_data = %q", found)
	}
}

// The real tables answer as the fake rows do: the session of realAccount (tokenOf) is read and cached.
func TestGetSessionOfARealRow(t *testing.T) {
	s, owner := realStore(t)
	h := newHarness(t, s, testBase)
	response := h.authRequest(http.MethodGet, "get-session", signedToken(tokenOf(owner)))
	if answer := answerOf(t, response); answer.User.ID != owner || answer.Session.Token != tokenOf(owner) {
		t.Fatalf("answer = %+v", answer)
	}
	if len(setCookies(response, dataCookie)) != 1 {
		t.Fatalf("Set-Cookie = %q", response.Header().Values("Set-Cookie"))
	}
	out := h.authRequest(http.MethodPost, "sign-out", signedToken(tokenOf(owner)))
	if out.Code != http.StatusOK {
		t.Fatalf("sign-out = %d %s", out.Code, out.Body)
	}
	if gone := h.authRequest(http.MethodGet, "get-session", signedToken(tokenOf(owner))); gone.Body.String() != "null" {
		t.Fatalf("after sign-out = %s", gone.Body)
	}
}

// The Sparklingstadt ID login was removed in typle-r v2.72.0; a session made with it before is read until it ends.
func TestGetSessionOfASidAccountStillAnswers(t *testing.T) {
	rows := rowsOf("token", time.Hour)
	row := rows.sessions["token"]
	row.session.UserID, row.user.ID, row.user.Email = "sid:abc123", "sid:abc123", "sid:abc123@users.invalid"
	rows.sessions["token"] = row
	response := authHarness(t, rows).authRequest(http.MethodGet, "get-session", signedToken("token"))
	if response.Code != http.StatusOK || !strings.Contains(response.Body.String(), `"id":"sid:abc123"`) {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
}
