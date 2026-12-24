package web

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
)

// The callback of the GitHub login runs against the test database (the rows it makes are the point) and a fake GitHub
// whose token endpoint and /user answer what the test sets.

const signinPage = testBase + "/signin"

// callbackWorld is a handler over the test database with a clock the test can move, and the rows it made.
type callbackWorld struct {
	t     *testing.T
	store *store.Store
	conn  *pgx.Conn
	now   time.Time
	mu    sync.Mutex
	h     *harness
}

func newCallbackWorld(t *testing.T, change ...func(*Config)) *callbackWorld {
	t.Helper()
	connection := testDatabase(t)
	ctx := context.Background()
	s, err := store.OpenApp(ctx, connection)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	conn, err := pgx.Connect(ctx, connection)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close(context.Background()) })
	w := &callbackWorld{t: t, store: s, conn: conn, now: time.Now().UTC().Truncate(time.Millisecond)}
	w.h = w.harness(change...)
	return w
}

// harness is another handler over the same database and clock.
func (w *callbackWorld) harness(change ...func(*Config)) *harness {
	return newHarness(w.t, w.store, testBase, append([]func(*Config){func(c *Config) {
		c.Now = func() time.Time {
			w.mu.Lock()
			defer w.mu.Unlock()
			return w.now
		}
	}}, change...)...)
}

func (w *callbackWorld) advance(d time.Duration) {
	w.mu.Lock()
	w.now = w.now.Add(d)
	w.mu.Unlock()
}

// user deletes the user id (with its accounts and sessions) when the test ends.
func (w *callbackWorld) user(id string) string {
	w.t.Cleanup(func() {
		_, _ = w.conn.Exec(context.Background(), `DELETE FROM typle_auth_users WHERE id = $1`, id)
	})
	return id
}

func (w *callbackWorld) count(sql string, args ...any) int {
	w.t.Helper()
	var n int
	if err := w.conn.QueryRow(context.Background(), sql, args...).Scan(&n); err != nil {
		w.t.Fatal(err)
	}
	return n
}

type userInDB struct {
	name, email string
	verified    bool
	image       *string
}

func (w *callbackWorld) userRow(id string) (userInDB, bool) {
	w.t.Helper()
	var u userInDB
	err := w.conn.QueryRow(context.Background(), `SELECT name, email, email_verified, image FROM typle_auth_users WHERE id = $1`, id).
		Scan(&u.name, &u.email, &u.verified, &u.image)
	if err == pgx.ErrNoRows {
		return u, false
	}
	if err != nil {
		w.t.Fatal(err)
	}
	return u, true
}

// account is the user of an account row and how many of its token columns are not NULL.
func (w *callbackWorld) account(provider, accountID string) (userID string, tokens int, scope *string) {
	w.t.Helper()
	err := w.conn.QueryRow(context.Background(), `SELECT user_id, num_nonnulls(access_token, refresh_token, id_token,
		access_token_expires_at, refresh_token_expires_at), scope FROM typle_auth_accounts WHERE provider_id = $1 AND account_id = $2`,
		provider, accountID).Scan(&userID, &tokens, &scope)
	if err != nil && err != pgx.ErrNoRows {
		w.t.Fatal(err)
	}
	return userID, tokens, scope
}

func (w *callbackWorld) sessions(userID string) int {
	return w.count(`SELECT count(*) FROM typle_auth_sessions WHERE user_id = $1`, userID)
}

func (w *callbackWorld) verifications(state string) int {
	return w.count(`SELECT count(*) FROM typle_auth_verifications WHERE identifier = $1`, auth.StateIdentifier(state))
}

// login is a login started with sign-in/social: its state, the signed state cookie, and the provider's query.
type login struct {
	state, cookie string
	query         url.Values
}

func (w *callbackWorld) start(h *harness, body string) login {
	w.t.Helper()
	response := h.socialLogin(body)
	if response.Code != http.StatusOK {
		w.t.Fatalf("start = %d %s", response.Code, response.Body)
	}
	location, err := url.Parse(response.Header().Get("Location"))
	if err != nil {
		w.t.Fatal(err)
	}
	query := location.Query()
	state := query.Get("state")
	w.t.Cleanup(func() {
		_, _ = w.conn.Exec(context.Background(), `DELETE FROM typle_auth_verifications WHERE identifier = $1`, auth.StateIdentifier(state))
	})
	return login{state: state, cookie: cookieOf(w.t, response, stateCookie), query: query}
}

// back is the provider sending the browser back: GET /api/auth/callback/<provider>?<query>, with the state cookie of l
// (when l is not nil) and the other cookies.
func (h *harness) back(provider, query string, l *login, cookies map[string]string) *httptest.ResponseRecorder {
	all := map[string]string{}
	if l != nil {
		all[stateCookie] = l.cookie
	}
	for name, value := range cookies {
		all[name] = value
	}
	return h.authRequest(http.MethodGet, "callback/"+provider+"?"+query, all)
}

var stateExpired = session.Expire(auth.StateCookie(false))

// expectRedirect checks a 302 to location with an empty JSON body, as better-call answers c.redirect, and the
// Set-Cookie values in their order.
func expectRedirect(t *testing.T, response *httptest.ResponseRecorder, location string, cookies ...string) {
	t.Helper()
	if response.Code != http.StatusFound || response.Header().Get("Location") != location || response.Body.Len() != 0 ||
		response.Header().Get("Content-Type") != "application/json" {
		t.Fatalf("response = %d %q %v; want 302 to %s", response.Code, response.Body, response.Header(), location)
	}
	if cookies != nil {
		got := response.Header().Values("Set-Cookie")
		if strings.Join(got, "\n") != strings.Join(cookies, "\n") {
			t.Fatalf("Set-Cookie = %q\nwant         %q", got, cookies)
		}
	}
}

// expectSignedIn checks the cookies of a login that went through (the state cookie removed, then the session's) and
// answers the session row's token.
func expectSignedIn(t *testing.T, response *httptest.ResponseRecorder, location, userID string) session.CachePayload {
	t.Helper()
	expectRedirect(t, response, location)
	got := response.Header().Values("Set-Cookie")
	if len(got) < 3 || got[0] != stateExpired || !strings.HasPrefix(got[1], tokenCookie+"=") ||
		!strings.HasSuffix(got[1], "; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax") || !strings.HasPrefix(got[2], dataCookie+"=") {
		t.Fatalf("Set-Cookie = %q", got)
	}
	payload, ok := session.DecodeCache(cookieOf(t, response, dataCookie), testSecret, time.Now())
	if !ok || payload.User.ID != userID || payload.Session.UserID != userID {
		t.Fatalf("cache = %+v, %v", payload, ok)
	}
	if token, ok := session.Token(cookieOf(t, response, tokenCookie), testSecret); !ok || token != payload.Session.Token {
		t.Fatalf("token cookie = %q", token)
	}
	return payload
}

// fakeGithub is GitHub's token endpoint and /user.
type fakeGithub struct {
	*httptest.Server
	mu           sync.Mutex
	tokenAnswer  string
	tokenStatus  int
	profile      string
	userStatus   int
	tokenBodies  []string
	tokenHeaders []http.Header
	userHeaders  []http.Header
}

func newFakeGithub(t *testing.T) *fakeGithub {
	f := &fakeGithub{tokenAnswer: `{"access_token":"gho_t","token_type":"bearer","scope":""}`, tokenStatus: 200, userStatus: 200}
	f.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		f.mu.Lock()
		defer f.mu.Unlock()
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/login/oauth/access_token":
			body, _ := io.ReadAll(r.Body)
			f.tokenBodies = append(f.tokenBodies, string(body))
			f.tokenHeaders = append(f.tokenHeaders, r.Header.Clone())
			w.WriteHeader(f.tokenStatus)
			_, _ = w.Write([]byte(f.tokenAnswer))
		case r.Method == http.MethodGet && r.URL.Path == "/user":
			f.userHeaders = append(f.userHeaders, r.Header.Clone())
			w.WriteHeader(f.userStatus)
			_, _ = w.Write([]byte(f.profile))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	t.Cleanup(f.Close)
	return f
}

func withFakeGithub(f *fakeGithub) func(*Config) {
	return func(c *Config) {
		withGitHub(c)
		c.GitHubEndpoints = auth.GitHubEndpoints{Authorize: f.URL + "/login/oauth/authorize", Token: f.URL + "/login/oauth/access_token", User: f.URL + "/user"}
		c.HTTPClient = f.Client()
	}
}

func randomGithubID() string {
	random := make([]byte, 8)
	_, _ = rand.Read(random)
	return fmt.Sprint(binary.BigEndian.Uint64(random) >> 12)
}

func TestGithubCallbackMakesTheUserWithoutTheAddress(t *testing.T) {
	github := newFakeGithub(t)
	w := newCallbackWorld(t, withFakeGithub(github))
	id := randomGithubID()
	userID := w.user("github:" + id)
	github.profile = `{"id":` + id + `,"login":"ann","name":"","avatar_url":"https://a/1","email":"ann@example.test"}`

	l := w.start(w.h, `{"provider":"github","callbackURL":"/play","errorCallbackURL":"/signin"}`)
	response := w.h.back("github", "code=c1&state="+l.state, &l, nil)
	payload := expectSignedIn(t, response, "/play", userID)
	if payload.User.Name != "ann" || payload.User.Email != userID+"@users.invalid" {
		t.Fatalf("cached user = %+v", payload.User)
	}

	// The code went to GitHub as authorizationCodeRequest sends it, with the verifier of the login's challenge.
	if len(github.tokenBodies) != 1 {
		t.Fatalf("token requests = %q", github.tokenBodies)
	}
	form, _ := url.ParseQuery(github.tokenBodies[0])
	sum := sha256.Sum256([]byte(form.Get("code_verifier")))
	if base64.RawURLEncoding.EncodeToString(sum[:]) != l.query.Get("code_challenge") {
		t.Fatalf("code_verifier %q is not of the challenge", form.Get("code_verifier"))
	}
	want := "grant_type=authorization_code&code=c1&code_verifier=" + form.Get("code_verifier") + "&redirect_uri=" +
		url.QueryEscape(testBase+"/api/auth/callback/github") + "&client_id=github-client&client_secret=github-secret"
	if github.tokenBodies[0] != want || github.tokenHeaders[0].Get("Accept") != "application/json" ||
		github.tokenHeaders[0].Get("Content-Type") != "application/x-www-form-urlencoded" {
		t.Fatalf("token request = %q %v", github.tokenBodies[0], github.tokenHeaders[0])
	}
	if len(github.userHeaders) != 1 || github.userHeaders[0].Get("Authorization") != "Bearer gho_t" ||
		github.userHeaders[0].Get("User-Agent") != "better-auth" {
		t.Fatalf("user requests = %v", github.userHeaders)
	}

	// The user: its ID from GitHub's, the address made up from it (GitHub's is not read), named by the login.
	u, ok := w.userRow(userID)
	if !ok || u.name != "ann" || u.email != userID+"@users.invalid" || !u.verified || u.image == nil || *u.image != "https://a/1" {
		t.Fatalf("user = %+v, %v", u, ok)
	}
	owner, tokens, scope := w.account("github", id)
	if owner != userID || tokens != 0 || scope == nil || *scope != "" {
		t.Fatalf("account = %q, %d tokens, scope %v", owner, tokens, scope)
	}
	if w.sessions(userID) != 1 || w.verifications(l.state) != 0 {
		t.Fatalf("sessions %d, verifications %d", w.sessions(userID), w.verifications(l.state))
	}
	var expires time.Time
	if err := w.conn.QueryRow(context.Background(), `SELECT expires_at FROM typle_auth_sessions WHERE user_id = $1`, userID).Scan(&expires); err != nil ||
		!expires.Equal(w.now.Add(30*24*time.Hour)) {
		t.Fatalf("session ends %v, %v", expires, err)
	}
}

func TestGithubCallbackUpdatesTheNameButNotTheAddress(t *testing.T) {
	github := newFakeGithub(t)
	w := newCallbackWorld(t, withFakeGithub(github))
	id := randomGithubID()
	userID := w.user("github:" + id)
	github.profile = `{"id":` + id + `,"login":"ann","name":"Ann","avatar_url":"https://a/1"}`
	start := `{"provider":"github","callbackURL":"/play","newUserCallbackURL":"/welcome"}`

	// A new user goes to newUserCallbackURL, a known one to callbackURL.
	l := w.start(w.h, start)
	expectSignedIn(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/welcome", userID)
	github.profile = `{"id":` + id + `,"login":"ann","name":" Ann Lee ","avatar_url":"https://a/2"}`
	if _, err := w.conn.Exec(context.Background(), `UPDATE typle_auth_users SET updated_at = now() - interval '1 day' WHERE id = $1`, userID); err != nil {
		t.Fatal(err)
	}
	l = w.start(w.h, start)
	payload := expectSignedIn(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/play", userID)
	if payload.User.Name != "Ann Lee" || payload.User.Image == nil || *payload.User.Image != "https://a/2" {
		t.Fatalf("cached user = %+v", payload.User)
	}
	u, _ := w.userRow(userID)
	if u.name != "Ann Lee" || u.email != userID+"@users.invalid" || u.image == nil || *u.image != "https://a/2" {
		t.Fatalf("user = %+v", u)
	}
	if n := w.count(`SELECT count(*) FROM typle_auth_users WHERE id = $1 AND updated_at > now() - interval '1 minute'`, userID); n != 1 {
		t.Fatal("updated_at was not moved")
	}
	if owner, tokens, _ := w.account("github", id); owner != userID || tokens != 0 || w.sessions(userID) != 2 {
		t.Fatalf("account %q, %d tokens, %d sessions", owner, tokens, w.sessions(userID))
	}
}

func TestCallbackStateChecks(t *testing.T) {
	github := newFakeGithub(t)
	w := newCallbackWorld(t, withFakeGithub(github))
	id := randomGithubID()
	userID := w.user("github:" + id)
	github.profile = `{"id":` + id + `,"login":"ann","avatar_url":"https://a/1"}`
	start := `{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}`

	// No state: the error page of onAPIError (AUTH_URL's /signin). Nor a state that is no verification row.
	expectRedirect(t, w.h.back("github", "code=c", nil, nil), signinPage+"?error=state_not_found", []string{}...)
	expectRedirect(t, w.h.back("github", "code=c&state=", nil, nil), signinPage+"?error=state_not_found")
	expectRedirect(t, w.h.back("github", "code=c&state=nothing", nil, nil), signinPage+"?error=state_mismatch")
	// A query the schema refuses (a name twice).
	expectRedirect(t, w.h.back("github", "code=c&code=d&state=x", nil, nil), signinPage+"?error=invalid_callback_request")

	// Without the state cookie, or with another one, the state's errorURL; the row stays for the browser that has the
	// cookie (Ruling 6: Better Auth deletes it only once the cookie checks out).
	l := w.start(w.h, start)
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, nil, nil), "/oops?error=state_mismatch", []string{}...)
	other := login{cookie: session.Sign("another", testSecret)}
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &other, nil), "/oops?error=state_mismatch", []string{}...)
	unsigned := login{cookie: l.state}
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &unsigned, nil), "/oops?error=state_mismatch", []string{}...)
	if w.verifications(l.state) != 1 || w.sessions(userID) != 0 {
		t.Fatalf("verifications %d, sessions %d", w.verifications(l.state), w.sessions(userID))
	}
	expectSignedIn(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/play", userID)
	// Once: the same state again is no row.
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &l, nil), signinPage+"?error=state_mismatch", []string{}...)

	// 10 minutes later the state has ended: its row and cookie go, and the login fails.
	l = w.start(w.h, start)
	w.advance(11 * time.Minute)
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/oops?error=state_mismatch", stateExpired)
	if w.verifications(l.state) != 0 || w.sessions(userID) != 1 {
		t.Fatalf("verifications %d, sessions %d", w.verifications(l.state), w.sessions(userID))
	}

	// The provider's error, with its description; then a callback without a code. Each takes its state.
	l = w.start(w.h, start)
	expectRedirect(t, w.h.back("github", "state="+l.state+"&error=access_denied&error_description=The+user+said+no", &l, nil),
		"/oops?error=access_denied&error_description=The+user+said+no", stateExpired)
	l = w.start(w.h, start)
	expectRedirect(t, w.h.back("github", "state="+l.state, &l, nil), "/oops?error=no_code", stateExpired)
	if w.verifications(l.state) != 0 {
		t.Fatal("the state was kept")
	}
	// Without an errorCallbackURL the error page is onAPIError's.
	l = w.start(w.h, `{"provider":"github","callbackURL":"/play"}`)
	expectRedirect(t, w.h.back("github", "state="+l.state, &l, nil), signinPage+"?error=no_code", stateExpired)

	// GitHub refuses the code (it answers 200 with an error): invalid_code. It does not answer the profile:
	// unable_to_get_user_info.
	github.tokenAnswer = `{"error":"bad_verification_code"}`
	l = w.start(w.h, start)
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/oops?error=invalid_code", stateExpired)
	github.tokenAnswer, github.tokenStatus = `{"access_token":"t"}`, 500
	l = w.start(w.h, start)
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/oops?error=invalid_code", stateExpired)
	github.tokenStatus, github.userStatus = 200, 401
	l = w.start(w.h, start)
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/oops?error=unable_to_get_user_info", stateExpired)
	// A profile githubUser throws on: 500 without a body.
	github.userStatus, github.profile = 200, `{"id":`+id+`,"name":5}`
	l = w.start(w.h, start)
	if r := w.h.back("github", "code=c&state="+l.state, &l, nil); r.Code != 500 || r.Body.Len() != 0 || len(r.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("response = %d %q %v", r.Code, r.Body, r.Header())
	}
	if w.sessions(userID) != 1 {
		t.Fatalf("sessions = %d", w.sessions(userID))
	}

	// A provider that is not configured is found only after the state is read.
	l = w.start(w.h, start)
	expectRedirect(t, w.harness().back("github", "code=c&state="+l.state, &l, nil), "/oops?error=oauth_provider_not_found", stateExpired)
}

// A user with the address of the login's account but no account row (made otherwise) is not linked to it
// (accountLinking is off): account_not_linked, and nothing is made.
func TestCallbackDoesNotLinkAnExistingUser(t *testing.T) {
	github := newFakeGithub(t)
	w := newCallbackWorld(t, withFakeGithub(github))
	id := randomGithubID()
	userID := w.user("github:" + id)
	if _, err := w.conn.Exec(context.Background(), `INSERT INTO typle_auth_users (id, name, email, email_verified) VALUES ($1, 'Old', $2, true)`,
		userID, userID+"@users.invalid"); err != nil {
		t.Fatal(err)
	}
	github.profile = `{"id":` + id + `,"login":"ann"}`
	l := w.start(w.h, `{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}`)
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/oops?error=account_not_linked", stateExpired)
	if owner, _, _ := w.account("github", id); owner != "" || w.sessions(userID) != 0 {
		t.Fatalf("account %q, sessions %d", owner, w.sessions(userID))
	}
	// A GitHub id that makes no account ID (typle-r's user-create hook throws): unable_to_create_user.
	github.profile = `{"id":"abc` + id + `","login":"ann"}`
	l = w.start(w.h, `{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}`)
	expectRedirect(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/oops?error=unable_to_create_user", stateExpired)
	if owner, _, _ := w.account("github", "abc"+id); owner != "" {
		t.Fatalf("account of %q made", owner)
	}
}

// The Sparklingstadt ID login was removed in typle-r v2.72.0; the links made for it stay in the database, and the
// account opens with GitHub as before.
func TestGithubCallbackOfAnAccountLinkedToASidOpensIt(t *testing.T) {
	github := newFakeGithub(t)
	w := newCallbackWorld(t, withFakeGithub(github))
	id := randomGithubID()
	userID := w.user("github:" + id)
	if _, err := w.conn.Exec(context.Background(), `INSERT INTO typle_auth_users (id, name, email, email_verified) VALUES ($1, 'Old', $2, true)`,
		userID, userID+"@users.invalid"); err != nil {
		t.Fatal(err)
	}
	if _, err := w.conn.Exec(context.Background(), `INSERT INTO typle_auth_accounts (id, account_id, provider_id, user_id) VALUES
		($1, $2, 'github', $4), ($3, $5, 'sid', $4)`, "go-gh-"+id, id, "go-sid-"+id, userID, "t"+id); err != nil {
		t.Fatal(err)
	}
	github.profile = `{"id":` + id + `,"login":"ann"}`
	l := w.start(w.h, `{"provider":"github","callbackURL":"/home"}`)
	expectSignedIn(t, w.h.back("github", "code=c&state="+l.state, &l, nil), "/home", userID)
	if owner, _, _ := w.account("sid", "t"+id); owner != userID {
		t.Fatalf("the link's user = %q", owner)
	}
}

// Its callback is not found, as any /api/auth path the logins do not use.
func TestSidCallbackIsNotFound(t *testing.T) {
	response := authHarness(t, &verificationStore{}, withGitHub).authRequest(http.MethodGet, "callback/sid?code=c&state=s", nil)
	if response.Code != http.StatusNotFound || strings.TrimSpace(response.Body.String()) != `{"error":"notFound"}` {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
}
