package web

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// verificationStore keeps the verification rows a login start makes.
type verificationStore struct {
	fakeStore
	rows      []verificationRow
	createErr error
}

type verificationRow struct {
	identifier, value string
	expiresAt         time.Time
}

func (v *verificationStore) CreateVerification(_ context.Context, identifier, value string, expiresAt time.Time) error {
	if v.createErr != nil {
		return v.createErr
	}
	v.rows = append(v.rows, verificationRow{identifier, value, expiresAt})
	return nil
}

const (
	stateCookie = "better-auth.state"
	githubID    = "github-client"
)

func withGitHub(c *Config) { c.GitHub = &auth.OAuthClient{ID: githubID, Secret: "github-secret"} }

// authPost is a POST to /api/auth from the app's own origin with this body and Content-Type ("" sends none).
func (h *harness) authPost(path, contentType, body string, change ...func(*http.Request)) *httptest.ResponseRecorder {
	r := httptest.NewRequest(http.MethodPost, "/api/auth/"+path, strings.NewReader(body))
	r.Header.Set("Origin", testBase)
	if contentType != "" {
		r.Header.Set("Content-Type", contentType)
	}
	for _, f := range change {
		f(r)
	}
	response := httptest.NewRecorder()
	h.handler.ServeHTTP(response, r)
	return response
}

func (h *harness) socialLogin(body string, change ...func(*http.Request)) *httptest.ResponseRecorder {
	return h.authPost("sign-in/social", "application/json", body, change...)
}

func expectAuthError(t *testing.T, response *httptest.ResponseRecorder, status int, body string) {
	t.Helper()
	if response.Code != status || response.Body.String() != body || response.Header().Get("Content-Type") != "application/json" {
		t.Fatalf("response = %d %q %v; want %d %s", response.Code, response.Body, response.Header(), status, body)
	}
}

// startedLogin checks the answer of a login that went to its provider, and returns the provider's URL, its query and
// the state the verification row holds.
func startedLogin(t *testing.T, response *httptest.ResponseRecorder, store *verificationStore) (*url.URL, url.Values, auth.StateData) {
	t.Helper()
	var answer struct {
		URL      string `json:"url"`
		Redirect bool   `json:"redirect"`
	}
	if response.Code != http.StatusOK || json.Unmarshal(response.Body.Bytes(), &answer) != nil || !answer.Redirect ||
		response.Body.String() != `{"url":"`+answer.URL+`","redirect":true}` || response.Header().Get("Location") != answer.URL {
		t.Fatalf("response = %d %q %v", response.Code, response.Body, response.Header())
	}
	provider, err := url.Parse(answer.URL)
	if err != nil {
		t.Fatal(err)
	}
	query := provider.Query()
	state := query.Get("state")
	if len(store.rows) != 1 || store.rows[0].identifier != "auth-state:"+state || !store.rows[0].expiresAt.Equal(authNow.Add(10*time.Minute)) {
		t.Fatalf("verification rows = %+v (state %q)", store.rows, state)
	}
	var data auth.StateData
	if err := json.Unmarshal([]byte(store.rows[0].value), &data); err != nil {
		t.Fatal(err)
	}
	if data.OAuthState != state || data.ExpiresAt != authNow.Add(10*time.Minute).UnixMilli() || len(data.CodeVerifier) != 128 {
		t.Fatalf("state data = %+v", data)
	}
	if got := query.Get("code_challenge"); query.Get("code_challenge_method") != "S256" || got != auth.CodeChallenge(data.CodeVerifier) {
		t.Fatalf("code challenge = %q", got)
	}
	cookies := setCookies(response, stateCookie)
	if len(cookies) != 1 || cookies[0] != stateCookie+"="+session.Sign(state, testSecret)+"; Max-Age=300; Path=/; HttpOnly; SameSite=Lax" {
		t.Fatalf("state cookie = %q (all %q)", cookies, response.Header().Values("Set-Cookie"))
	}
	return provider, query, data
}

func TestGithubLoginStarts(t *testing.T) {
	store := &verificationStore{}
	response := authHarness(t, store, withGitHub).socialLogin(`{"provider":"github","callbackURL":"/play","errorCallbackURL":"/signin"}`)
	provider, query, data := startedLogin(t, response, store)
	if provider.Scheme+"://"+provider.Host+provider.Path != "https://github.com/login/oauth/authorize" {
		t.Fatalf("provider = %s", provider)
	}
	if query.Get("response_type") != "code" || query.Get("client_id") != githubID ||
		query.Get("redirect_uri") != testBase+"/api/auth/callback/github" || query.Has("scope") || query.Has("nonce") || query.Has("prompt") {
		t.Fatalf("query = %v", query)
	}
	if data.CallbackURL != "/play" || data.ErrorURL != "/signin" || data.IDTokenNonce != "" {
		t.Fatalf("state data = %+v", data)
	}
	// The value is JSON.stringify's: the keys in generateState's order.
	if want := `{"callbackURL":"/play","codeVerifier":"` + data.CodeVerifier + `","errorURL":"/signin","expiresAt":` +
		jsonNumber(data.ExpiresAt) + `,"oauthState":"` + data.OAuthState + `"}`; store.rows[0].value != want {
		t.Fatalf("value = %s\nwant    %s", store.rows[0].value, want)
	}
}

func jsonNumber(n int64) string {
	b, _ := json.Marshal(n)
	return string(b)
}

// What else the body may ask of the authorization URL (scopes, loginHint, additionalParams), the redirect it may turn
// off, and the callbackURL that defaults to AUTH_URL.
func TestGithubLoginTakesTheBodysParameters(t *testing.T) {
	store := &verificationStore{}
	response := authHarness(t, store, withGitHub).socialLogin(`{"provider":"github","scopes":["read:user"],"loginHint":"alice",` +
		`"additionalParams":{"allow_signup":"false"},"newUserCallbackURL":"/welcome","requestSignUp":true,"additionalData":{"from":"menu"}}`)
	_, query, data := startedLogin(t, response, store)
	if query.Get("scope") != "read:user" || query.Get("login_hint") != "alice" || query.Get("allow_signup") != "false" {
		t.Fatalf("query = %v", query)
	}
	if data.CallbackURL != testBase || data.NewUserURL != "/welcome" || data.RequestSignUp == nil || !*data.RequestSignUp {
		t.Fatalf("state data = %+v", data)
	}
	if !strings.HasPrefix(store.rows[0].value, `{"from":"menu","callbackURL":"http://localhost:3000",`) {
		t.Fatalf("value = %s", store.rows[0].value)
	}

	store = &verificationStore{}
	response = authHarness(t, store, withGitHub).socialLogin(`{"provider":"github","disableRedirect":true}`)
	if response.Code != http.StatusOK || !strings.HasSuffix(response.Body.String(), `","redirect":false}`) || response.Header().Get("Location") != "" ||
		len(store.rows) != 1 {
		t.Fatalf("response = %d %q %v", response.Code, response.Body, response.Header())
	}
}

// sidServer is a Sparklingstadt ID whose discovery document can be broken.
func sidServer(t *testing.T) (*httptest.Server, *atomic.Bool) {
	t.Helper()
	var broken atomic.Bool
	var server *httptest.Server
	server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/.well-known/openid-configuration" || broken.Load() {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"issuer":"` + server.URL + `","authorization_endpoint":"` + server.URL + `/authorize","token_endpoint":"` +
			server.URL + `/token","jwks_uri":"` + server.URL + `/jwks","id_token_signing_alg_values_supported":["RS256"]}`))
	}))
	t.Cleanup(server.Close)
	return server, &broken
}

func withSID(server *httptest.Server) func(*Config) {
	return func(c *Config) {
		c.SID = &auth.SIDConfig{Issuer: server.URL, ID: "sid-client", Secret: "sid-secret"}
		c.HTTPClient = server.Client()
	}
}

func TestSidLoginStartsWithNonceAndAsksForThePasswordAfterASignOut(t *testing.T) {
	server, broken := sidServer(t)

	// A Sparklingstadt ID that cannot be reached is no provider (genericOAuth skips it), and it is asked again next time.
	broken.Store(true)
	store := &verificationStore{}
	response := authHarness(t, store, withSID(server)).socialLogin(`{"provider":"sid","callbackURL":"/play"}`)
	expectAuthError(t, response, http.StatusNotFound, `{"message":"Provider not found","code":"PROVIDER_NOT_FOUND"}`)
	if len(store.rows) != 0 || len(response.Header().Values("Set-Cookie")) != 0 {
		t.Fatalf("rows %v, cookies %q", store.rows, response.Header().Values("Set-Cookie"))
	}
	broken.Store(false)

	response = authHarness(t, store, withSID(server)).socialLogin(`{"provider":"sid","callbackURL":"/play","errorCallbackURL":"/signin"}`)
	provider, query, data := startedLogin(t, response, store)
	if provider.Scheme+"://"+provider.Host+provider.Path != server.URL+"/authorize" {
		t.Fatalf("provider = %s", provider)
	}
	if query.Get("client_id") != "sid-client" || query.Get("scope") != "openid email profile" ||
		query.Get("redirect_uri") != testBase+"/api/auth/callback/sid" || query.Has("prompt") {
		t.Fatalf("query = %v", query)
	}
	if len(data.IDTokenNonce) != 32 || query.Get("nonce") != data.IDTokenNonce {
		t.Fatalf("nonce = %q, state %+v", query.Get("nonce"), data)
	}

	// After a sign-out the relogin cookie is there (any value), and the login asks for the password.
	store = &verificationStore{}
	response = authHarness(t, store, withSID(server)).socialLogin(`{"provider":"sid","callbackURL":"/play"}`, func(r *http.Request) {
		r.AddCookie(&http.Cookie{Name: auth.SIDReloginCookie, Value: "1"})
	})
	_, query, _ = startedLogin(t, response, store)
	if query.Get("prompt") != "login" {
		t.Fatalf("query = %v", query)
	}
	// GitHub is not asked for it.
	store = &verificationStore{}
	response = authHarness(t, store, withSID(server), withGitHub).socialLogin(`{"provider":"github"}`, func(r *http.Request) {
		r.AddCookie(&http.Cookie{Name: auth.SIDReloginCookie, Value: "1"})
	})
	if _, query, _ = startedLogin(t, response, store); query.Has("prompt") {
		t.Fatalf("query = %v", query)
	}
}

// originCheckMiddleware: callbackURL (of the body, or else of the query), redirectTo, errorCallbackURL and
// newUserCallbackURL must be a safe path of this site or a URL at AUTH_URL's origin.
func TestLoginMayOnlyComeBackToThisSite(t *testing.T) {
	for _, c := range []struct {
		body, query string
		status      int
		answer      string
	}{
		{`{"provider":"github","callbackURL":"https://evil.example/"}`, "", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
		{`{"provider":"github","callbackURL":"//evil.example"}`, "", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
		{`{"provider":"github","callbackURL":"/\\evil.example"}`, "", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
		{`{"provider":"github","callbackURL":"/%2F/evil.example"}`, "", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
		{`{"provider":"github","callbackURL":"javascript:alert(1)"}`, "", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
		{`{"provider":"github"}`, "?callbackURL=https%3A%2F%2Fevil.example", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
		{`{"provider":"github","errorCallbackURL":"https://evil.example"}`, "", 403, `{"message":"Invalid errorCallbackURL","code":"INVALID_ERROR_CALLBACK_URL"}`},
		{`{"provider":"github","newUserCallbackURL":"https://evil.example"}`, "", 403, `{"message":"Invalid newUserCallbackURL","code":"INVALID_NEW_USER_CALLBACK_URL"}`},
		{`{"provider":"github","redirectTo":"https://evil.example"}`, "", 403, `{"message":"Invalid redirectURL","code":"INVALID_REDIRECT_URL"}`},
		{`{"provider":"github","callbackURL":5}`, "", 400, `{"message":"Invalid callbackURL: expected a string"}`},
		{`{"provider":"github"}`, "?callbackURL=/a&callbackURL=/b", 400, `{"message":"Invalid callbackURL: expected a string"}`},
		// The first that fails is answered: callbackURL before errorCallbackURL.
		{`{"provider":"github","errorCallbackURL":"https://evil.example","callbackURL":"https://evil.example"}`, "", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
		// The URLs are looked at before the idToken is refused.
		{`{"provider":"github","callbackURL":"https://evil.example","idToken":{"token":"x"}}`, "", 403, `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`},
	} {
		store := &verificationStore{}
		h := authHarness(t, store, withGitHub)
		response := h.authPost("sign-in/social"+c.query, "application/json", c.body)
		if response.Code != c.status || response.Body.String() != c.answer || len(store.rows) != 0 {
			t.Errorf("%s %s: response = %d %q, rows %v", c.body, c.query, response.Code, response.Body, store.rows)
		}
	}
	for _, back := range []string{"/play", testBase + "/play", "http://LOCALHOST:3000/x", "/play?x=//evil.example#y"} {
		store := &verificationStore{}
		response := authHarness(t, store, withGitHub).socialLogin(`{"provider":"github","callbackURL":"` + back + `","errorCallbackURL":"/signin"}`)
		if _, _, data := startedLogin(t, response, store); data.CallbackURL != back {
			t.Errorf("callbackURL = %q, want %q", data.CallbackURL, back)
		}
	}
}

func TestLoginWithAnIDTokenIsRefused(t *testing.T) {
	for _, body := range []string{`{"provider":"github","idToken":{"token":"x"}}`, `{"provider":"google","idToken":null}`, `{"provider":5,"idToken":1}`} {
		store := &verificationStore{}
		response := authHarness(t, store, withGitHub).socialLogin(body)
		expectAuthError(t, response, http.StatusBadRequest, `{"message":"A login starts at the provider"}`)
		if len(store.rows) != 0 {
			t.Fatalf("rows = %v", store.rows)
		}
	}
}

func TestUnknownProviderIsNotFound(t *testing.T) {
	const notFound = `{"message":"Provider not found","code":"PROVIDER_NOT_FOUND"}`
	expectAuthError(t, authHarness(t, &verificationStore{}, withGitHub).socialLogin(`{"provider":"google"}`), http.StatusNotFound, notFound)
	// A provider that is not configured is none.
	expectAuthError(t, authHarness(t, &verificationStore{}).socialLogin(`{"provider":"github"}`), http.StatusNotFound, notFound)
	expectAuthError(t, authHarness(t, &verificationStore{}, withGitHub).socialLogin(`{"provider":"sid"}`), http.StatusNotFound, notFound)
}

// The body is checked as socialSignInBodySchema checks it (zod's messages, as better-call joins them), after the URLs.
func TestSocialLoginBodyIsValidated(t *testing.T) {
	for body, message := range map[string]string{
		``:                                      `[body] Invalid input: expected object, received undefined`,
		`[]`:                                    `[body] Invalid input: expected object, received array`,
		`"github"`:                              `[body] Invalid input: expected object, received string`,
		`null`:                                  `[body] Invalid input: expected object, received null`,
		`{}`:                                    `[body.provider] Invalid input`,
		`{"provider":true}`:                     `[body.provider] Invalid input`,
		`{"provider":"github","callbackURL":0}`: `[body.callbackURL] Invalid input: expected string, received number`,
		`{"provider":"github","disableRedirect":"x","scopes":[1,"a",{}],"loginHint":3}`: `[body.disableRedirect] Invalid input: expected boolean, received string; ` +
			`[body.scopes.0] Invalid input: expected string, received number; [body.scopes.2] Invalid input: expected string, received object; ` +
			`[body.loginHint] Invalid input: expected string, received number`,
		`{"requestSignUp":1,"newUserCallbackURL":false,"errorCallbackURL":null}`: `[body.newUserCallbackURL] Invalid input: expected string, received boolean; ` +
			`[body.errorCallbackURL] Invalid input: expected string, received null; [body.provider] Invalid input; ` +
			`[body.requestSignUp] Invalid input: expected boolean, received number`,
		`{"provider":"github","scopes":"a"}`:                       `[body.scopes] Invalid input: expected array, received string`,
		`{"provider":"github","additionalParams":{"b":"1","a":2}}`: `[body.additionalParams.a] Invalid input: expected string, received number`,
		`{"provider":"github","additionalParams":[]}`:              `[body.additionalParams] Invalid input: expected record, received array`,
		`{"provider":"github","additionalParams":{"state":"x"}}`: `[body.additionalParams] additionalParams cannot include reserved OAuth parameters: ` +
			`state, client_id, redirect_uri, response_type, code_challenge, code_challenge_method, nonce, scope`,
		`{"provider":"github","additionalData":"x"}`: `[body.additionalData] Invalid input: expected record, received string`,
	} {
		store := &verificationStore{}
		contentType := "application/json"
		if body == "" {
			contentType = "" // No body at all: better-call reads it as undefined.
		}
		response := authHarness(t, store, withGitHub).authPost("sign-in/social", contentType, body)
		want := validationAnswer(message)
		if response.Code != http.StatusBadRequest || response.Body.String() != want || len(store.rows) != 0 {
			t.Errorf("%s: response = %d %s\nwant %s", body, response.Code, response.Body, want)
		}
	}
}

// validationAnswer is better-call's 400 for a body its schema refuses.
func validationAnswer(message string) string {
	quoted, _ := json.Marshal(message)
	return `{"message":` + string(quoted) + `,"code":"VALIDATION_ERROR"}`
}

func TestSocialLoginFailures(t *testing.T) {
	// The verification row cannot be made: generateState does not await generateGenericState, so the database's error
	// is no APIError and better-call answers 500 without a body, its headers (the state cookie) dropped.
	store := &verificationStore{createErr: errors.New("database down")}
	h := authHarness(t, store, withGitHub)
	response := h.socialLogin(`{"provider":"github","callbackURL":"/play"}`)
	if response.Code != http.StatusInternalServerError || response.Body.Len() != 0 || response.Header().Get("Location") != "" {
		t.Fatalf("database down = %d %q %v", response.Code, response.Body, response.Header())
	}
	if len(response.Header().Values("Set-Cookie")) != 0 || len(h.reports) != 1 || h.reports[0] != "auth.sign-in.social" {
		t.Fatalf("cookies %q, reports %v", response.Header().Values("Set-Cookie"), h.reports)
	}
	// Without a database Better Auth does not start.
	response = authHarness(t, nil, withGitHub).socialLogin(`{"provider":"github"}`)
	if response.Code != http.StatusInternalServerError || response.Body.Len() != 0 {
		t.Fatalf("no database = %d %q", response.Code, response.Body)
	}
	// Another origin, with a cookie: validateOrigin, after the body is read.
	response = authHarness(t, &verificationStore{}, withGitHub).socialLogin(`{"provider":"github"}`, func(r *http.Request) {
		r.Header.Set("Origin", "https://evil.example")
		r.AddCookie(&http.Cookie{Name: "x", Value: "y"})
	})
	expectAuthError(t, response, http.StatusForbidden, `{"message":"Invalid origin","code":"INVALID_ORIGIN"}`)
	response = authHarness(t, &verificationStore{}, withGitHub).socialLogin(`{`, func(r *http.Request) {
		r.Header.Set("Origin", "https://evil.example")
		r.AddCookie(&http.Cookie{Name: "x", Value: "y"})
	})
	expectAuthError(t, response, http.StatusBadRequest, `{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}`)
}

// better-call's getBody, for every /api/auth POST (allowedMediaTypes is application/json): another Content-Type is
// 415, a body without one is 415 unless it is empty, and JSON that does not parse is 400. Then originCheckMiddleware
// looks at callbackURL. sign-out, sign-in/local and sign-in/demo answer so too.
func TestAuthPostsReadTheirBodyAsBetterCallDoes(t *testing.T) {
	const (
		notJSON   = `{"message":"Content-Type \"application/x-www-form-urlencoded\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}`
		plain     = `{"message":"Content-Type \"Text/Plain; charset=utf-8\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}`
		noType    = `{"message":"Content-Type is required. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}`
		malformed = `{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}`
		untrusted = `{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}`
	)
	for _, path := range []string{"sign-in/social", "sign-out", "sign-in/local", "sign-in/demo"} {
		for _, c := range []struct {
			contentType, body string
			status            int
			answer            string
		}{
			{"application/x-www-form-urlencoded", "provider=github", 415, notJSON},
			{"Text/Plain; charset=utf-8", `{}`, 415, plain},
			{"", `{}`, 415, noType},
			{"application/json", `{`, 400, malformed},
			{"application/json", ``, 400, malformed},
			{"application/json; charset=utf-8", `{"provider":"github"} x`, 400, malformed},
			{"application/json", `{"provider":"github","callbackURL":"https://evil.example"}`, 403, untrusted},
		} {
			store := newUserStore()
			h := loginHarness(t, store, withGitHub)
			response := h.authPost(path, c.contentType, c.body)
			if response.Code != c.status || response.Body.String() != c.answer || len(store.made) != 0 || len(store.deleted) != 0 ||
				len(response.Header().Values("Set-Cookie")) != 0 {
				t.Errorf("%s %q %q: response = %d %q %q", path, c.contentType, c.body, response.Code, response.Body, response.Header().Values("Set-Cookie"))
			}
		}
	}
}

// A JSON body that parses is what the logins take, whatever is in it; the callbackURL of this site passes.
func TestLoginsAndSignOutTakeAJSONBody(t *testing.T) {
	for _, path := range []string{"sign-in/local", "sign-in/demo"} {
		store := newUserStore()
		response := loginHarness(t, store).authPost(path, "application/json", `{"callbackURL":"/play","anything":[1]}`)
		if response.Code != http.StatusOK || len(store.made) != 1 {
			t.Errorf("%s: response = %d %q", path, response.Code, response.Body)
		}
		// A body that is no object is no matter to an endpoint without a body schema.
		store = newUserStore()
		if response := loginHarness(t, store).authPost(path, "application/json", `[1]`); response.Code != http.StatusOK {
			t.Errorf("%s array: response = %d %q", path, response.Code, response.Body)
		}
	}
	response := loginHarness(t, newUserStore()).authPost("sign-out", "application/json", `{"callbackURL":"/"}`)
	if response.Code != http.StatusOK || response.Body.String() != `{"success":true}` {
		t.Fatalf("sign-out = %d %q", response.Code, response.Body)
	}
	// sign-out's body schema: an optional object of callbackURL, disableRedirect and state.
	for body, message := range map[string]string{
		`[]`:                                `[body] Invalid input: expected object, received array`,
		`null`:                              `[body] Invalid input: expected object, received null`,
		`{"disableRedirect":"a","state":1}`: `[body.disableRedirect] Invalid input: expected boolean, received string; [body.state] Invalid input: expected string, received number`,
	} {
		store := newUserStore()
		response := loginHarness(t, store).authPost("sign-out", "application/json", body)
		want := validationAnswer(message)
		if response.Code != http.StatusBadRequest || response.Body.String() != want || len(response.Header().Values("Set-Cookie")) != 0 {
			t.Errorf("sign-out %s: response = %d %s", body, response.Code, response.Body)
		}
	}
}
