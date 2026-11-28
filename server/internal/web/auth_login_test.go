package web

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// userStore is a database of users and the sessions made for them, as the login's store calls answer them.
type userStore struct {
	rowStore
	users         map[string]session.UserRow
	made          []session.SessionRow
	madeIP        []string
	madeAgent     []string
	createUserErr error
	createErr     error
	findUserErr   error
	creates       int
}

func newUserStore() *userStore {
	return &userStore{rowStore: rowStore{sessions: map[string]rowOfSession{}}, users: map[string]session.UserRow{}}
}

func (u *userStore) FindUser(_ context.Context, id string) (session.UserRow, bool, error) {
	if u.findUserErr != nil {
		return session.UserRow{}, false, u.findUserErr
	}
	row, ok := u.users[id]
	return row, ok, nil
}

func (u *userStore) CreateUser(_ context.Context, row session.UserRow) (session.UserRow, error) {
	u.creates++
	if u.createUserErr != nil {
		return session.UserRow{}, u.createUserErr
	}
	row.CreatedAt, row.UpdatedAt = authNow, authNow
	u.users[row.ID] = row
	return row, nil
}

func (u *userStore) CreateSession(_ context.Context, userID string, expiresAt time.Time, ip, agent string) (session.SessionRow, error) {
	if u.createErr != nil {
		return session.SessionRow{}, u.createErr
	}
	row := session.SessionRow{ID: "id" + string(rune('0'+len(u.made))), Token: "token" + string(rune('0'+len(u.made))), UserID: userID,
		ExpiresAt: expiresAt, CreatedAt: authNow, UpdatedAt: authNow, IPAddress: &ip, UserAgent: &agent}
	u.made = append(u.made, row)
	u.madeIP = append(u.madeIP, ip)
	u.madeAgent = append(u.madeAgent, agent)
	return row, nil
}

// cookieOf is the value part of a Set-Cookie of response named name (up to its first ";").
func cookieOf(t *testing.T, response *httptest.ResponseRecorder, name string) string {
	t.Helper()
	found := setCookies(response, name)
	if len(found) != 1 {
		t.Fatalf("Set-Cookie %s = %q (all: %q)", name, found, response.Header().Values("Set-Cookie"))
	}
	value, _, _ := strings.Cut(strings.TrimPrefix(found[0], name+"="), ";")
	return value
}

const (
	demoAnswer  = `{"user":{"id":"demo:shared","name":"デモアカウント","image":""}}`
	localAnswer = `{"user":{"id":"github:0","name":"ローカル練習用","image":""}}`
)

// expectLoggedIn checks what both logins answer: the user, the signed token cookie of the session made, and the cache.
func expectLoggedIn(t *testing.T, response *httptest.ResponseRecorder, store *userStore, body string) {
	t.Helper()
	if response.Code != http.StatusOK || response.Body.String() != body || response.Header().Get("Content-Type") != "application/json" {
		t.Fatalf("response = %d %q %v", response.Code, response.Body, response.Header())
	}
	if len(store.made) != 1 {
		t.Fatalf("sessions made = %d", len(store.made))
	}
	row := store.made[0]
	tokenSet := setCookies(response, tokenCookie)
	if len(tokenSet) != 1 || tokenSet[0] != tokenCookie+"="+session.Sign(row.Token, testSecret)+"; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax" {
		t.Fatalf("session_token = %q", tokenSet)
	}
	cached := setCookies(response, dataCookie)
	if len(cached) != 1 || !strings.Contains(cached[0], "; Max-Age=300; Path=/; HttpOnly; SameSite=Lax") {
		t.Fatalf("session_data = %q", cached)
	}
	payload, ok := session.DecodeCache(cookieOf(t, response, dataCookie), testSecret, authNow)
	if !ok || payload.Session.Token != row.Token || payload.User.ID != row.UserID || payload.UpdatedAt != authNow.UnixMilli() {
		t.Fatalf("cache = %+v, %v", payload, ok)
	}
	if len(setCookies(response, dontCookie)) != 0 {
		t.Fatalf("dont_remember = %q", setCookies(response, dontCookie))
	}
}

func loginHarness(t *testing.T, s Store, change ...func(*Config)) *harness {
	t.Helper()
	return authHarness(t, s, append([]func(*Config){func(c *Config) { c.LocalLogin, c.DemoLogin = true, true }}, change...)...)
}

// The same checks as formCsrfMiddleware (validateFormCsrf of origin-check.mjs) for both logins.
func TestLoginsRefuseWhatFormCsrfRefuses(t *testing.T) {
	const invalid = `{"message":"Invalid origin","code":"INVALID_ORIGIN"}`
	const missing = `{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}`
	cases := map[string]struct {
		change func(*http.Request)
		status int
		body   string
	}{
		"cross-site navigation": {func(r *http.Request) {
			r.Header.Set("Sec-Fetch-Site", "cross-site")
			r.Header.Set("Sec-Fetch-Mode", "navigate")
		}, 403, crossSiteBlocked},
		// Fetch metadata of a cross-site fetch that is not a navigation: the origin is looked at, which is not ours.
		"cross-site fetch": {func(r *http.Request) {
			r.Header.Set("Sec-Fetch-Site", "cross-site")
			r.Header.Set("Sec-Fetch-Mode", "cors")
			r.Header.Set("Origin", "https://evil.example")
		}, 403, invalid},
		"fetch metadata without an origin": {func(r *http.Request) {
			r.Header.Del("Origin")
			r.Header.Set("Sec-Fetch-Mode", "cors")
		}, 403, missing},
		"another origin": {func(r *http.Request) { r.Header.Set("Origin", "https://evil.example") }, 403, invalid},
		"another referer": {func(r *http.Request) {
			r.Header.Del("Origin")
			r.Header.Set("Referer", "https://evil.example/x")
		}, 403, invalid},
		"a cookie and another origin": {func(r *http.Request) {
			r.Header.Set("Origin", "https://evil.example")
			r.AddCookie(&http.Cookie{Name: "x", Value: "y"})
		}, 403, invalid},
		"a cookie and no origin": {func(r *http.Request) {
			r.Header.Del("Origin")
			r.AddCookie(&http.Cookie{Name: "x", Value: "y"})
		}, 403, missing},
	}
	for _, path := range []string{"sign-in/local", "sign-in/demo"} {
		for name, c := range cases {
			store := newUserStore()
			response := loginHarness(t, store).authRequest(http.MethodPost, path, nil, c.change)
			if response.Code != c.status || response.Body.String() != c.body {
				t.Errorf("%s %s: response = %d %q", path, name, response.Code, response.Body)
			}
			if len(store.made) != 0 || len(store.users) != 0 || len(response.Header().Values("Set-Cookie")) != 0 {
				t.Errorf("%s %s: made %v, users %v", path, name, store.made, store.users)
			}
		}
	}
}

// A request with nothing to judge it by (curl) goes through, as validateFormCsrf lets it; so does a same-site navigation.
func TestLoginsAnswerRequestsWithoutBrowserHeaders(t *testing.T) {
	for _, change := range []func(*http.Request){
		func(r *http.Request) { r.Header.Del("Origin") },
		func(r *http.Request) {
			r.Header.Set("Sec-Fetch-Site", "same-origin")
			r.Header.Set("Sec-Fetch-Mode", "navigate")
		},
		func(r *http.Request) {
			r.Header.Set("Sec-Fetch-Site", "cross-site")
			r.Header.Set("Sec-Fetch-Mode", "cors")
		},
	} {
		store := newUserStore()
		response := loginHarness(t, store).authRequest(http.MethodPost, "sign-in/demo", nil, change)
		if response.Code != http.StatusOK {
			t.Errorf("response = %d %q", response.Code, response.Body)
		}
	}
}

func TestLoginsKeepToTheSettings(t *testing.T) {
	// Off: PathAllowed answers 404 before the handler.
	for _, path := range []string{"sign-in/local", "sign-in/demo"} {
		response := authHarness(t, newUserStore()).authRequest(http.MethodPost, path, nil)
		expectError(t, response, http.StatusNotFound, "notFound")
	}
	// Without the secret Better Auth does not start.
	response := loginHarness(t, newUserStore(), func(c *Config) { c.Secret = "" }).authRequest(http.MethodPost, "sign-in/demo", nil)
	if response.Code != http.StatusInternalServerError || response.Body.Len() != 0 {
		t.Fatalf("no secret = %d %q", response.Code, response.Body)
	}
	// GET is no login.
	response = loginHarness(t, newUserStore()).authRequest(http.MethodGet, "sign-in/demo", nil)
	expectError(t, response, http.StatusNotFound, "notFound")
}

func TestLocalLoginSignsInAsGithub0(t *testing.T) {
	store := newUserStore()
	h := loginHarness(t, store)
	response := h.authRequest(http.MethodPost, "sign-in/local", nil, func(r *http.Request) {
		r.Header.Set("User-Agent", "Mozilla/5.0")
		r.Header.Set("X-Forwarded-For", "203.0.113.9")
	})
	expectLoggedIn(t, response, store, localAnswer)
	user := store.users["github:0"]
	if user.Name != "ローカル練習用" || user.Email != "github:0@users.invalid" || !user.EmailVerified || user.Image == nil || *user.Image != "" {
		t.Fatalf("user = %+v", user)
	}
	if got := store.made[0].ExpiresAt; !got.Equal(authNow.Add(30 * 24 * time.Hour)) {
		t.Fatalf("expires = %v", got)
	}
	if store.madeIP[0] != "203.0.113.9" || store.madeAgent[0] != "Mozilla/5.0" {
		t.Fatalf("ip %q, agent %q", store.madeIP[0], store.madeAgent[0])
	}
	// The second login finds the user.
	h.authRequest(http.MethodPost, "sign-in/local", nil)
	if store.creates != 1 || len(store.made) != 2 || store.made[1].IPAddress == nil || *store.made[1].IPAddress != "" {
		t.Fatalf("creates %d, made %d", store.creates, len(store.made))
	}
}

func TestDemoLoginMakesTheUserOnceAndATwoDaySession(t *testing.T) {
	store := newUserStore()
	created := 0
	h := loginHarness(t, store, func(c *Config) {
		c.DemoCreated = func(context.Context) error {
			created++
			if _, ok := store.users["demo:shared"]; !ok {
				t.Error("DemoCreated was called before the user was made")
			}
			return nil
		}
	})
	h.authRequest(http.MethodPost, "sign-in/demo", nil)
	if created != 1 || store.creates != 1 {
		t.Fatalf("created %d, creates %d", created, store.creates)
	}
	user := store.users["demo:shared"]
	if user.Email != "demo:shared@users.invalid" || !user.EmailVerified || user.Name != "デモアカウント" {
		t.Fatalf("user = %+v", user)
	}
	if !store.made[0].ExpiresAt.Equal(authNow.Add(48 * time.Hour)) {
		t.Fatalf("expires = %v", store.made[0].ExpiresAt)
	}
	h.authRequest(http.MethodPost, "sign-in/demo", nil)
	if created != 1 || store.creates != 1 || len(store.made) != 2 {
		t.Fatalf("after the second: created %d, creates %d, made %d", created, store.creates, len(store.made))
	}
}

// Without DemoCreated the demo login still works.
func TestDemoLoginWithoutAResetHook(t *testing.T) {
	store := newUserStore()
	response := loginHarness(t, store).authRequest(http.MethodPost, "sign-in/demo", nil)
	if response.Code != http.StatusOK {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
}

func TestDemoLoginAnswersTheUser(t *testing.T) {
	store := newUserStore()
	response := loginHarness(t, store).authRequest(http.MethodPost, "sign-in/demo", nil)
	expectLoggedIn(t, response, store, demoAnswer)
}

// A browser that was not to remember (dont_remember) gets a cookie of its own session, and the cache with it, as
// setSessionCookie does.
func TestLoginKeepsADontRememberBrowser(t *testing.T) {
	store := newUserStore()
	h := loginHarness(t, store)
	response := h.authRequest(http.MethodPost, "sign-in/local", map[string]string{dontCookie: session.Sign("true", testSecret)})
	row := store.made[0]
	if got := setCookies(response, tokenCookie); len(got) != 1 || got[0] != tokenCookie+"="+session.Sign(row.Token, testSecret)+"; Path=/; HttpOnly; SameSite=Lax" {
		t.Fatalf("session_token = %q", got)
	}
	if got := setCookies(response, dontCookie); len(got) != 1 || got[0] != dontCookie+"="+session.Sign("true", testSecret)+"; Path=/; HttpOnly; SameSite=Lax" {
		t.Fatalf("dont_remember = %q", got)
	}
	if got := setCookies(response, dataCookie); len(got) != 1 || strings.Contains(got[0], "Max-Age") {
		t.Fatalf("session_data = %q", got)
	}
	// The cache lasts 60 s here, not the 300 of a browser that remembers.
	if _, ok := session.DecodeCache(cookieOf(t, response, dataCookie), testSecret, authNow.Add(59*time.Second)); !ok {
		t.Fatal("cache ended early")
	}
	if _, ok := session.DecodeCache(cookieOf(t, response, dataCookie), testSecret, authNow.Add(61*time.Second)); ok {
		t.Fatal("cache lasted past 60 s")
	}
	// A dont_remember cookie that does not check out is none.
	store2 := newUserStore()
	response = loginHarness(t, store2).authRequest(http.MethodPost, "sign-in/local", map[string]string{dontCookie: "true.forged"})
	if len(setCookies(response, dontCookie)) != 0 || !strings.Contains(setCookies(response, tokenCookie)[0], "Max-Age=2592000") {
		t.Fatalf("forged: %q", response.Header().Values("Set-Cookie"))
	}
}

func TestLoginsAnswer500WhenTheDatabaseFails(t *testing.T) {
	boom := errors.New("down")
	for name, change := range map[string]func(*userStore){
		"find user":      func(s *userStore) { s.findUserErr = boom },
		"create user":    func(s *userStore) { s.createUserErr = boom },
		"create session": func(s *userStore) { s.createErr = boom },
	} {
		store := newUserStore()
		change(store)
		h := loginHarness(t, store)
		response := h.authRequest(http.MethodPost, "sign-in/demo", nil)
		if response.Code != http.StatusInternalServerError || len(response.Header().Values("Set-Cookie")) != 0 {
			t.Errorf("%s: response = %d %q", name, response.Code, response.Body)
		}
		if len(h.reports) != 1 || h.reports[0] != "auth.sign-in.demo" {
			t.Errorf("%s: reports = %v", name, h.reports)
		}
	}
	// No database at all.
	h := loginHarness(t, nil)
	if response := h.authRequest(http.MethodPost, "sign-in/local", nil); response.Code != http.StatusInternalServerError {
		t.Fatalf("no store = %d", response.Code)
	}
}

// A reset that fails fails the login (Better Auth awaits created()), after the user is made.
func TestDemoLoginFailsWhenTheResetFails(t *testing.T) {
	store := newUserStore()
	h := loginHarness(t, store, func(c *Config) { c.DemoCreated = func(context.Context) error { return errors.New("reset") } })
	response := h.authRequest(http.MethodPost, "sign-in/demo", nil)
	if response.Code != http.StatusInternalServerError || len(store.made) != 0 || len(h.reports) != 1 {
		t.Fatalf("response = %d, made %d, reports %v", response.Code, len(store.made), h.reports)
	}
}

// Two first logins at once: the one whose insert loses finds the user the other made, and does not reset again.
func TestDemoLoginLosingTheRaceToMakeTheUser(t *testing.T) {
	store := newUserStore()
	racer := &racingStore{userStore: store}
	created := 0
	h := loginHarness(t, racer, func(c *Config) { c.DemoCreated = func(context.Context) error { created++; return nil } })
	response := h.authRequest(http.MethodPost, "sign-in/demo", nil)
	if response.Code != http.StatusOK || created != 0 || len(store.made) != 1 {
		t.Fatalf("response = %d %q, created %d", response.Code, response.Body, created)
	}
}

type racingStore struct{ *userStore }

func (r *racingStore) CreateUser(ctx context.Context, row session.UserRow) (session.UserRow, error) {
	_, _ = r.userStore.CreateUser(ctx, row) // The other request's insert.
	return session.UserRow{}, errors.New("duplicate key value violates unique constraint")
}

// The logins against the database: the rows they make read back through get-session with the cookie they set.
func TestLocalLoginAgainstTheDatabase(t *testing.T) {
	s, _ := realStore(t)
	ctx := context.Background()
	_, existed, err := s.FindUser(ctx, "github:0")
	if err != nil {
		t.Fatal(err)
	}
	h := loginHarness(t, s, func(c *Config) { c.Now = nil })
	response := h.authRequest(http.MethodPost, "sign-in/local", nil, func(r *http.Request) { r.Header.Set("X-Forwarded-For", "203.0.113.7") })
	if response.Code != http.StatusOK || response.Body.String() != localAnswer {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	token, ok := session.Token(cookieOf(t, response, tokenCookie), testSecret)
	if !ok {
		t.Fatal("the token cookie does not check out")
	}
	t.Cleanup(func() {
		_ = s.DeleteSession(ctx, token)
		if !existed {
			if conn, err := pgx.Connect(ctx, testDatabase(t)); err == nil {
				_, _ = conn.Exec(ctx, `DELETE FROM typle_auth_users WHERE id = 'github:0'`)
				conn.Close(ctx)
			}
		}
	})
	row, user, found, err := s.FindSession(ctx, token)
	if err != nil || !found {
		t.Fatalf("FindSession = %v, %v", found, err)
	}
	if user.ID != "github:0" || user.Email != "github:0@users.invalid" || !user.EmailVerified || user.Name != "ローカル練習用" ||
		user.Image == nil || *user.Image != "" {
		t.Fatalf("user = %+v", user)
	}
	if row.IPAddress == nil || *row.IPAddress != "203.0.113.7" || time.Until(row.ExpiresAt) < 29*24*time.Hour {
		t.Fatalf("session = %+v", row)
	}
	got := h.authRequest(http.MethodGet, "get-session", map[string]string{tokenCookie: cookieOfValue(response, tokenCookie)})
	if got.Code != http.StatusOK || !strings.Contains(got.Body.String(), `"id":"github:0"`) {
		t.Fatalf("get-session = %d %q", got.Code, got.Body)
	}
}

func cookieOfValue(response *httptest.ResponseRecorder, name string) string {
	value, _, _ := strings.Cut(strings.TrimPrefix(setCookies(response, name)[0], name+"="), ";")
	return value
}
