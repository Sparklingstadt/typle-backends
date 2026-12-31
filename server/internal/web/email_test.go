package web

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/mail"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
)

// The email login and the weekly report on a real database, with a fake Resend. The functions behind them are held to
// typle-r's own answers by the tests of internal/{auth,password,mail,workspace}.

const (
	firstPassword  = "first password 1!"
	secondPassword = "second password 2!"
)

type emailHarness struct {
	t       *testing.T
	handler http.Handler
	conn    *pgx.Conn
	tag     string
	now     time.Time
	// status is what the fake Resend answers.
	status int
	mu     sync.Mutex
	mails  []mail.Mail
}

func newEmailHarness(t *testing.T, change ...func(*Config)) *emailHarness {
	t.Helper()
	ctx := context.Background()
	s, err := store.OpenApp(ctx, testDatabase(t))
	if err != nil {
		t.Fatal(err)
	}
	conn, err := pgx.Connect(ctx, testDatabase(t))
	if err != nil {
		t.Fatal(err)
	}
	random := make([]byte, 8)
	_, _ = rand.Read(random)
	h := &emailHarness{t: t, conn: conn, tag: "go" + hex.EncodeToString(random), now: time.Now().UTC().Truncate(time.Millisecond), status: http.StatusOK}
	resend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var m mail.Mail
		data, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(data, &m)
		h.mu.Lock()
		defer h.mu.Unlock()
		if h.status == http.StatusOK {
			h.mails = append(h.mails, m)
		}
		w.WriteHeader(h.status)
	}))
	t.Cleanup(func() {
		resend.Close()
		for _, sql := range []string{`DELETE FROM typle_workspaces WHERE owner_id IN (SELECT id FROM typle_auth_users WHERE strpos(email, $1) > 0)`,
			`DELETE FROM typle_records WHERE owner_id IN (SELECT id FROM typle_auth_users WHERE strpos(email, $1) > 0)`,
			`DELETE FROM typle_auth_users WHERE strpos(email, $1) > 0`, `DELETE FROM typle_auth_limits WHERE strpos(key, $1) > 0`} {
			_, _ = conn.Exec(ctx, sql, h.tag)
		}
		conn.Close(ctx)
		s.Close()
	})
	base, _ := url.Parse(testBase)
	config := Config{Store: s, Secret: testSecret, BaseURL: base, CronSecret: "cron", MailScope: h.tag, Now: func() time.Time { return h.now },
		Mail: &mail.Sender{Key: "key", From: "Typle <a@example.test>", URL: resend.URL}, Background: func(work func()) { work() },
		Report: func(_ *http.Request, err error, operation string) { t.Logf("%s: %v", operation, err) }}
	for _, f := range change {
		f(&config)
	}
	h.handler = New(config)
	return h
}

// browser keeps the cookies it is given. Each has an address of its own.
type browser struct {
	*emailHarness
	ip  string
	jar map[string]string
}

func (h *emailHarness) browser(name string) *browser {
	return &browser{h, name + "-" + h.tag, map[string]string{}}
}

func (b *browser) do(method, path, body string, change ...func(*http.Request)) *httptest.ResponseRecorder {
	b.t.Helper()
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Origin", testBase)
	r.Header.Set("X-Forwarded-For", b.ip)
	if body != "" {
		r.Header.Set("Content-Type", "application/json")
	}
	for name, value := range b.jar {
		r.Header.Add("Cookie", name+"="+value)
	}
	if cookies := r.Header.Values("Cookie"); len(cookies) > 1 {
		r.Header.Set("Cookie", strings.Join(cookies, "; "))
	}
	for _, f := range change {
		f(r)
	}
	response := httptest.NewRecorder()
	b.handler.ServeHTTP(response, r)
	for _, set := range response.Header().Values("Set-Cookie") {
		pair, attributes, _ := strings.Cut(set, ";")
		name, value, _ := strings.Cut(pair, "=")
		if strings.Contains(attributes, "Max-Age=0") {
			delete(b.jar, name)
		} else {
			b.jar[name] = value
		}
	}
	return response
}

func (b *browser) post(path string, fields map[string]any) *httptest.ResponseRecorder {
	b.t.Helper()
	body, _ := json.Marshal(fields)
	return b.do(http.MethodPost, "/api/auth"+path, string(body))
}

func (b *browser) expect(path string, fields map[string]any, status int, body string) {
	b.t.Helper()
	if response := b.post(path, fields); response.Code != status || response.Body.String() != body {
		b.t.Fatalf("POST %s = %d %s; want %d %s", path, response.Code, response.Body, status, body)
	}
}

func (h *emailHarness) address(name string) string { return name + "." + h.tag + "@example.test" }

// link is the link of the latest mail, of which there are to be count, and token what follows #token= in it.
func (h *emailHarness) link(count int) (link, token string) {
	h.t.Helper()
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.mails) != count {
		h.t.Fatalf("%d mails were sent, want %d", len(h.mails), count)
	}
	link = regexp.MustCompile(`http\S+`).FindString(h.mails[count-1].Text)
	_, token, _ = strings.Cut(link, "#token=")
	return link, token
}

func (h *emailHarness) scan(to any, sql string, arguments ...any) {
	h.t.Helper()
	if err := h.conn.QueryRow(context.Background(), sql, arguments...).Scan(to); err != nil {
		h.t.Fatal(err)
	}
}

// signedUp is a browser signed in to a new, confirmed account.
func (h *emailHarness) signedUp(name string) (*browser, string) {
	h.t.Helper()
	b, email, sent := h.browser(name), h.address(name), len(h.mails)
	b.expect("/sign-up/email", map[string]any{"email": email, "password": firstPassword}, 200, statusTrue)
	_, token := h.link(sent + 1)
	b.expect("/confirm-email", map[string]any{"token": token}, 200, `{"status":"signedIn"}`)
	return b, email
}

func TestEmailLoginIsOffWithoutMail(t *testing.T) {
	h := newHarness(t, fakeStore{}, testBase)
	for _, path := range []string{"/api/auth/sign-in/email", "/api/auth/confirm-email", "/api/unsubscribe"} {
		r := httptest.NewRequest(http.MethodPost, path, strings.NewReader("{}"))
		response := httptest.NewRecorder()
		h.handler.ServeHTTP(response, r)
		expectError(t, response, http.StatusNotFound, "notFound")
	}
	r := httptest.NewRequest(http.MethodGet, "/api/account/weekly-report", nil)
	response := httptest.NewRecorder()
	h.handler.ServeHTTP(response, r)
	expectError(t, response, http.StatusNotFound, "notFound")
}

func TestSignUpConfirmAndSignIn(t *testing.T) {
	h := newEmailHarness(t)
	b, email := h.browser("a"), h.address("a")
	b.expect("/sign-up/email", map[string]any{"email": " " + strings.ToUpper(email), "password": "password 1234"}, 400, invalidPassword)
	b.expect("/sign-up/email", map[string]any{"email": " " + strings.ToUpper(email), "password": firstPassword, "callbackURL": "/edit", "id": "x", "name": "Eve"}, 200, statusTrue)
	link, token := h.link(1)
	if !strings.HasPrefix(link, testBase+"/verified?returnTo=%2Fedit#token=") {
		t.Fatalf("link = %s", link)
	}
	var id string
	h.scan(&id, `SELECT id FROM typle_auth_users WHERE email = $1 AND NOT email_verified AND name = $2`, email, "a."+h.tag)
	if !auth.IsEmailAccount(id) {
		t.Fatalf("id = %s", id)
	}
	b.expect("/sign-in/email", map[string]any{"email": email, "password": firstPassword}, 403, emailNotVerified)

	// Whoever has the link but neither the browser nor the password gets no further.
	other := h.browser("b")
	other.expect("/confirm-email", map[string]any{"token": token}, 200, `{"status":"password"}`)
	other.expect("/confirm-email", map[string]any{"token": token, "password": secondPassword}, 401, invalidEmailOrPassword)
	b.expect("/confirm-email", map[string]any{"token": token}, 200, `{"status":"signedIn"}`)
	other.expect("/confirm-email", map[string]any{"token": token, "password": firstPassword}, 200, `{"status":"confirmed"}`)
	if len(b.jar) != 2 { // session_token and session_data; the signup cookie is gone.
		t.Fatalf("cookies = %v", b.jar)
	}

	response := other.post("/sign-in/email", map[string]any{"email": email, "password": firstPassword, "rememberMe": false})
	if response.Code != 200 || !strings.Contains(response.Body.String(), `"user":{"name":"a.`) {
		t.Fatalf("sign-in = %d %s", response.Code, response.Body)
	}
	var hours int
	h.scan(&hours, `SELECT min(extract(epoch FROM expires_at) - extract(epoch FROM $2::timestamptz))::int / 3600 FROM typle_auth_sessions WHERE user_id = $1`, id, h.now)
	if hours != 24 || other.jar["better-auth.dont_remember"] == "" {
		t.Fatalf("a login not to be remembered lasts %d h, cookies %v", hours, other.jar)
	}
}

func TestSignUpDoesNotTellWhetherAnAddressIsTaken(t *testing.T) {
	h := newEmailHarness(t)
	_, email := h.signedUp("a")
	b := h.browser("b")
	taken := b.post("/sign-up/email", map[string]any{"email": email, "password": secondPassword})
	free := b.post("/sign-up/email", map[string]any{"email": h.address("free"), "password": secondPassword})
	shape := func(r *httptest.ResponseRecorder) string {
		return regexp.MustCompile(`=[^;]+`).ReplaceAllString(strings.Join(r.Header().Values("Set-Cookie"), "\n"), "=") + r.Body.String()
	}
	if taken.Code != 200 || free.Code != 200 || shape(taken) != shape(free) {
		t.Fatalf("taken: %d %s, free: %d %s", taken.Code, shape(taken), free.Code, shape(free))
	}
	if h.mails[1].Subject != mail.Registered("ja", "").Subject {
		t.Fatalf("the owner got %q", h.mails[1].Subject)
	}
	h.browser("c").expect("/sign-in/email", map[string]any{"email": email, "password": firstPassword + "x"}, 401, invalidEmailOrPassword)
}

func TestSignUpReplacesAnAccountNobodyConfirmed(t *testing.T) {
	h := newEmailHarness(t)
	attacker, owner, email := h.browser("x"), h.browser("o"), h.address("a")
	attacker.expect("/sign-up/email", map[string]any{"email": email, "password": firstPassword}, 200, statusTrue)
	_, old := h.link(1)
	owner.expect("/sign-up/email", map[string]any{"email": email, "password": secondPassword}, 200, statusTrue)
	attacker.expect("/confirm-email", map[string]any{"token": old}, 400, invalidToken)
	_, token := h.link(2)
	attacker.expect("/confirm-email", map[string]any{"token": token}, 200, `{"status":"password"}`)
	owner.expect("/confirm-email", map[string]any{"token": token}, 200, `{"status":"signedIn"}`)
}

func TestFailedLoginsAreLimited(t *testing.T) {
	h := newEmailHarness(t)
	_, email := h.signedUp("a")
	b := h.browser("b")
	for i := 0; i < 5; i++ {
		b.expect("/sign-in/email", map[string]any{"email": email, "password": secondPassword}, 401, invalidEmailOrPassword)
	}
	b.expect("/sign-in/email", map[string]any{"email": email, "password": firstPassword}, 401, invalidEmailOrPassword)
	h.now = h.now.Add(15 * time.Minute)
	if response := b.post("/sign-in/email", map[string]any{"email": email, "password": firstPassword}); response.Code != 200 {
		t.Fatalf("after the block: %d %s", response.Code, response.Body)
	}
	var left int
	h.scan(&left, `SELECT count(*) FROM typle_auth_limits WHERE key = $1`, auth.LoginFailEmail(email).Key)
	if left != 0 {
		t.Fatal("a right password did not clear the failures")
	}
}

func TestMailsAreLimited(t *testing.T) {
	h := newEmailHarness(t)
	email := h.address("a")
	for _, name := range []string{"a", "b", "c", "d"} {
		h.browser(name).expect("/request-password-reset", map[string]any{"email": email}, 200, statusTrue)
	}
	var count int
	h.scan(&count, `SELECT count FROM typle_auth_limits WHERE key = $1`, auth.MailTarget(email).Key)
	if count != 3 {
		t.Fatalf("counted %d requests for an address", count)
	}
	b := h.browser("many")
	for i := 0; i < 5; i++ {
		b.expect("/sign-up/email", map[string]any{"email": h.address(string(rune('p' + i))), "password": firstPassword}, 200, statusTrue)
	}
	b.expect("/sign-up/email", map[string]any{"email": h.address("z"), "password": firstPassword}, 429, tooManyRequests)
}

func TestResetPassword(t *testing.T) {
	h := newEmailHarness(t)
	b, email := h.signedUp("a")
	other := h.browser("b")
	other.expect("/request-password-reset", map[string]any{"email": email}, 200, statusTrue)
	link, token := h.link(2)
	if !strings.HasPrefix(link, testBase+"/reset-password#token=") {
		t.Fatalf("link = %s", link)
	}
	other.expect("/reset-password", map[string]any{"token": token, "newPassword": "short"}, 400, weakPassword)
	other.expect("/reset-password", map[string]any{"token": token, "newPassword": secondPassword}, 200, statusTrue)
	other.expect("/reset-password", map[string]any{"token": token, "newPassword": firstPassword}, 400, invalidToken)
	if response := b.do(http.MethodGet, "/api/auth/get-session?disableCookieCache=1", ""); response.Body.String() != "null" {
		t.Fatalf("a session outlived the reset: %s", response.Body)
	}
	other.expect("/sign-in/email", map[string]any{"email": email, "password": firstPassword}, 401, invalidEmailOrPassword)

	other.expect("/request-password-reset", map[string]any{"email": email}, 200, statusTrue)
	_, token = h.link(3)
	h.now = h.now.Add(auth.ResetLifetime + time.Second)
	other.expect("/reset-password", map[string]any{"token": token, "newPassword": firstPassword}, 400, invalidToken)
}

func TestChangePassword(t *testing.T) {
	h := newEmailHarness(t)
	b, email := h.signedUp("a")
	other := h.browser("b")
	if response := other.post("/sign-in/email", map[string]any{"email": email, "password": firstPassword}); response.Code != 200 {
		t.Fatalf("sign-in = %d", response.Code)
	}
	h.browser("c").expect("/change-password", map[string]any{"currentPassword": firstPassword, "newPassword": secondPassword}, 401, unauthorized)
	b.expect("/change-password", map[string]any{"currentPassword": secondPassword, "newPassword": secondPassword}, 400, invalidPassword)
	b.expect("/change-password", map[string]any{"currentPassword": firstPassword, "newPassword": secondPassword, "revokeOtherSessions": false}, 200, statusTrue)
	const fresh = "/api/auth/get-session?disableCookieCache=1"
	if response := b.do(http.MethodGet, fresh, ""); !strings.Contains(response.Body.String(), email) {
		t.Fatalf("this browser was signed out: %s", response.Body)
	}
	if response := other.do(http.MethodGet, fresh, ""); response.Body.String() != "null" {
		t.Fatalf("the other browser was not: %s", response.Body)
	}
	// An account of another login has no password.
	owner := realAccount(t)
	github := h.browser("g")
	github.jar["better-auth.session_token"] = session.Sign(tokenOf(owner), testSecret)
	github.expect("/change-password", map[string]any{"currentPassword": firstPassword, "newPassword": secondPassword}, 400, credentialNotFound)
}

func TestWeeklyReportSettingAndRun(t *testing.T) {
	h := newEmailHarness(t)
	const path = "/api/account/weekly-report"
	h.now = time.Date(2026, 12, 23, 3, 0, 0, 0, time.UTC)
	b, email := h.signedUp("a")
	expect := func(response *httptest.ResponseRecorder, status int, body string) {
		t.Helper()
		if response.Code != status || strings.TrimSuffix(response.Body.String(), "\n") != body {
			t.Fatalf("answer = %d %s; want %d %s", response.Code, response.Body, status, body)
		}
	}
	run := func(want string) {
		t.Helper()
		expect(h.browser("cron").do(http.MethodGet, reportsPath, "", func(r *http.Request) { r.Header.Set("Authorization", "Bearer cron") }), 200, want)
	}
	// The rows of other tests and runs are not this one's.
	if _, err := h.conn.Exec(context.Background(), `DELETE FROM typle_weekly_reports`); err != nil {
		t.Fatal(err)
	}
	expect(b.do(http.MethodGet, path, ""), 200, `{"enabled":true}`)
	expect(b.do(http.MethodPut, path, `{"timeZone":"Mars/Base"}`), 400, `{"error":"invalidWorkspace"}`)
	expect(b.do(http.MethodPut, path, `{"timeZone":"Asia/Tokyo"}`), 200, `{"enabled":true}`)
	expect(h.browser("x").do(http.MethodGet, reportsPath, ""), 401, `{"error":"loginRequired"}`)
	run(`{"sent":0,"empty":0,"failed":0,"left":false}`)

	var id, stop string
	h.scan(&id, `SELECT id FROM typle_auth_users WHERE email = $1`, email)
	h.scan(&stop, `SELECT stop_token::text FROM typle_weekly_reports WHERE owner_id = $1`, id)
	expectStatus := func(response *httptest.ResponseRecorder, status int) {
		t.Helper()
		if response.Code != status {
			t.Fatalf("answer = %d %s", response.Code, response.Body)
		}
	}
	expectStatus(b.do(http.MethodPut, "/api/workspace", payload(id, `"revision":0,"lists":[`+aList("one", "One")+`]`)), 200)
	expectStatus(b.do(http.MethodPost, "/api/workspace/records", payload(id, `"listId":"one","record":{"id":"r1","time":61,"date":"2026-12-22T03:00:00.000Z","mistakes":0,"accuracy":90}`)), 201)

	// The next Monday in Japan, first with Resend refusing the mail: the week stays due.
	h.now = time.Date(2026, 12, 27, 22, 0, 0, 0, time.UTC)
	h.status = http.StatusTooManyRequests
	run(`{"sent":0,"empty":0,"failed":1,"left":true}`)
	h.status = http.StatusOK
	run(`{"sent":1,"empty":0,"failed":0,"left":false}`)
	run(`{"sent":0,"empty":0,"failed":0,"left":false}`)
	sent := h.mails[len(h.mails)-1]
	if !strings.Contains(sent.Text, "One: 1回") || sent.Headers["List-Unsubscribe"] != "<"+testBase+"/api/unsubscribe?token="+stop+">" {
		t.Fatalf("mail = %+v", sent)
	}
	h.now = h.now.AddDate(0, 0, 7)
	run(`{"sent":0,"empty":1,"failed":0,"left":false}`)

	// The mail's own link stops it, with neither a session nor the app's Origin; a look at it does not.
	stranger := h.browser("s")
	expectStatus(stranger.do(http.MethodGet, "/api/unsubscribe?token="+stop, ""), 303)
	expect(b.do(http.MethodGet, path, ""), 200, `{"enabled":true}`)
	expectStatus(stranger.do(http.MethodPost, "/api/unsubscribe?token="+stop, "", func(r *http.Request) { r.Header.Del("Origin") }), 200)
	expect(b.do(http.MethodPut, path, `{"timeZone":"UTC"}`), 200, `{"enabled":false}`)
	expectStatus(stranger.do(http.MethodPost, "/api/unsubscribe?token=broken", ""), 400)
}
