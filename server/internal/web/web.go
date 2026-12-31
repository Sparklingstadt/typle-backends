// Package web is the Go backend of typle-r: every /api path that the Next.js Route Handlers (src/app/api and
// src/server) answer, as one http.Handler that answers them the same way, so that the pages served by Next.js work with
// it in their place (docs/superpowers/specs/2026-11-28-full-backend-replacement-design.md; typle-r's E2E checks it,
// e2e/README.md). That is /api/health, /api/workspace and /api/workspace/records (first written for the backend
// comparison, docs/superpowers/specs/2026-11-19-backend-compare-design.md), /api/account/signout-everywhere,
// /api/demo/reset, /api/account/weekly-report, /api/weekly-report/send, /api/unsubscribe, and the Better Auth paths under /api/auth that typle-r's authPaths allows (auth_*.go; the rules they
// follow are in docs/better-auth-contract.md). The pure logic of the logins is package auth. It is served by the Vercel
// Go function api/go.go (server/vercel) and, for local runs and the E2E, by server/cmd/typle-web.
package web

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/mail"
	"github.com/sparklingstadt/typle-backends/server/internal/operation"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
)

// Store is what the handlers need of the database.
type Store interface {
	Ping(ctx context.Context) error
	ReadRevision(ctx context.Context, owner string) (*store.Saved, error)
	WriteRevision(ctx context.Context, owner string, revision int, change store.Change) (*store.Saved, error)
	operation.Writer
	SessionSource
	AuthStore
	EmailStore
	ReportStore
}

// AuthStore is the rows of Better Auth's internal adapter that /api/auth reads, writes and deletes (store.Store's
// sessions, users, verifications and accounts).
type AuthStore interface {
	FindSession(ctx context.Context, token string) (session.SessionRow, session.UserRow, bool, error)
	DeleteSession(ctx context.Context, token string) error
	// DeleteUserSessions signs a user out of every device; DeleteEndedSessions clears a user's ended sessions
	// (store.Store.DeleteUserSessions and DeleteEndedSessions).
	DeleteUserSessions(ctx context.Context, userID string) error
	DeleteEndedSessions(ctx context.Context, userID string, now time.Time) error
	// The logins make the user the first time, and a session each time (store.Store.FindUser, CreateUser, CreateSession).
	FindUser(ctx context.Context, id string) (session.UserRow, bool, error)
	CreateUser(ctx context.Context, user session.UserRow) (session.UserRow, error)
	CreateSession(ctx context.Context, userID string, expiresAt time.Time, ip, userAgent string) (session.SessionRow, error)
	// A GitHub login keeps its OAuth state in a verification row while the browser is at the
	// provider, and its callback reads it back and deletes it (store.Store.CreateVerification, FindVerification and
	// DeleteVerification).
	CreateVerification(ctx context.Context, identifier, value string, expiresAt time.Time) error
	FindVerification(ctx context.Context, identifier string) (value string, ok bool, err error)
	DeleteVerification(ctx context.Context, identifier string) error
	// The callback finds the user of the provider account, or makes both, and copies the provider's name and image onto
	// the user (store.Store.FindAccount, FindUserByEmail, CreateOAuthUser, UpdateAccountOnSignIn, UpdateUserProfile).
	FindAccount(ctx context.Context, providerID, accountID string) (userID string, ok bool, err error)
	FindUserByEmail(ctx context.Context, email string) (bool, error)
	CreateOAuthUser(ctx context.Context, user session.UserRow, providerID, accountID, scope string) (session.UserRow, error)
	UpdateAccountOnSignIn(ctx context.Context, providerID, accountID string) error
	UpdateUserProfile(ctx context.Context, userID, name string, image *string) error
}

// EmailStore is what the email login needs besides: its limits, and its users with their passwords (store/email.go).
type EmailStore interface {
	CountHit(ctx context.Context, limit auth.Limit, now time.Time) (counted bool, err error)
	UndoHit(ctx context.Context, key string, now time.Time) error
	ClearHits(ctx context.Context, key string) error
	PruneLimits(ctx context.Context, now time.Time) error
	EmailUser(ctx context.Context, email string) (user session.UserRow, hash string, ok bool, err error)
	PasswordHash(ctx context.Context, userID string) (hash string, err error)
	DeleteUnconfirmed(ctx context.Context, email string) error
	CreateEmailUser(ctx context.Context, user session.UserRow, hash string) error
	ConfirmUser(ctx context.Context, userID string) (ok bool, err error)
	ResetUser(ctx context.Context, identifier string, now time.Time) (userID string, ok bool, err error)
	ResetPassword(ctx context.Context, identifier, userID, hash string) (ok bool, err error)
	ChangePassword(ctx context.Context, userID, hash string, expiresAt time.Time, ip, userAgent string) (session.SessionRow, error)
}

// ReportStore is who gets the weekly report mail (store/reports.go).
type ReportStore interface {
	ReportEnabled(ctx context.Context, owner string) (enabled bool, err error)
	SaveReport(ctx context.Context, owner string, enabled *bool, locale string, timeZone *string, week string) (on bool, err error)
	StopReports(ctx context.Context, token string) error
	DueReports(ctx context.Context, latest string) ([]store.DueReport, error)
	MoveReport(ctx context.Context, owner, from, to string) (ok bool, err error)
}

// SessionSource reads the user of a Better Auth session by its token (store.Store.SessionUser).
type SessionSource interface {
	SessionUser(ctx context.Context, token string, now time.Time) (session.Session, bool, error)
}

// Config holds what the handlers depend on.
type Config struct {
	// Store is the database. nil means it cannot be opened (no DATABASE_URL), which the routes answer with 503
	// databaseUnavailable where the Next.js routes do.
	Store Store
	// Secret is BETTER_AUTH_SECRET, which signs the session cookie; without it no session can be read (503
	// databaseUnavailable, as when Better Auth fails to start). BaseURL is where the app is served (AUTH_URL): its scheme
	// picks the cookie's name and its origin is the only one a write may come from. Without BaseURL the login settings
	// are missing, and /api/workspace and /api/workspace/records answer 503 authUnavailable, as readLoginSettings
	// returning null does in src/server/workspace.ts. DemoLogin is DEMO_LOGIN=1: without it the demo account's sessions
	// are refused.
	Secret    string
	BaseURL   *url.URL
	DemoLogin bool
	// LocalLogin, GitHub, CronSecret and CookieCacheSeconds are the rest of the login settings (Login). GitHubEndpoints
	// are the URLs of the GitHub login, which the tests replace; the zero value means GitHub's own.
	LocalLogin         bool
	GitHub             *auth.OAuthClient
	CronSecret         string
	CookieCacheSeconds int
	GitHubEndpoints    auth.GitHubEndpoints
	// HTTPClient makes the requests to GitHub (its token endpoint and profile); http.DefaultClient when nil.
	HTTPClient *http.Client
	// Mail and MailScope are those of Login; Mail nil turns the email login and the weekly report off. Background runs the
	// sending of a login's mail beside the answer, so that neither its time nor a failure tells whether an address has an
	// account; a goroutine when nil.
	Mail       *mail.Sender
	MailScope  string
	Background func(work func())
	// NodeEnv is NODE_ENV; the rate limit of /api/auth is on only for "production", as Better Auth's default. In
	// "development" and "test" a request without a forwarded address is of 127.0.0.1, as getIP says.
	NodeEnv string
	// DemoCreated is called by the demo login when it makes the demo user, as the `created` of demoLogin in
	// src/server/demoLogin.ts is (it puts the sample in the account, src/server/demoReset.ts). nil does nothing; an error
	// fails the login.
	DemoCreated func(ctx context.Context) error
	// Now is the clock; time.Now when nil.
	Now func() time.Time
	// Report is told of a failure that is answered with a 503, with the operation that failed (such as
	// "workspace.read"). When nil the failure is only logged.
	Report func(r *http.Request, err error, operation string)
}

type server struct {
	config  Config
	limiter *auth.Limiter
}

// The paths and the methods each serves, as the route files of src/app/api export them. Any other method is a 405
// with the Allow header, answered before anything else is looked at, as Next.js calls those exports first.
var routes = map[string][]string{
	"/api/health":            {http.MethodGet, http.MethodHead},
	"/api/workspace":         {http.MethodGet, http.MethodHead, http.MethodPut},
	"/api/workspace/records": {http.MethodPost, http.MethodDelete},

	"/api/account/signout-everywhere": {http.MethodPost},
	"/api/demo/reset":                 {http.MethodGet},
	"/api/account/weekly-report":      {http.MethodGet, http.MethodPut},
	"/api/weekly-report/send":         {http.MethodGet},
	"/api/unsubscribe":                {http.MethodGet, http.MethodPost},
}

// requestTimeout is how long the work of one request may take (the database's and the sign-in providers'), under the
// minute typle-web gives an answer.
const requestTimeout = 30 * time.Second

// New serves typle-r's /api paths; any other path is a 404 notFound.
func New(c Config) http.Handler {
	if c.GitHubEndpoints == (auth.GitHubEndpoints{}) {
		c.GitHubEndpoints = auth.DefaultGitHubEndpoints()
	}
	if c.CookieCacheSeconds == 0 {
		c.CookieCacheSeconds = auth.CookieCacheSeconds("")
	}
	s := &server{config: c}
	s.limiter = auth.NewLimiter(s.now)
	return withSecurityHeaders(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// The pool has five connections, and a statement that waits (on a row lock, or a database that stopped answering)
		// would keep one for as long as its client stays: the request's work is given up after requestTimeout instead,
		// which the handlers answer as any failure of the database.
		timeout := requestTimeout
		if r.URL.Path == reportsPath {
			timeout = reportsTimeout
		}
		ctx, cancel := context.WithTimeout(r.Context(), timeout)
		defer cancel()
		r = r.WithContext(ctx)
		// An /api/auth path is answered only where auth.PathAllowed says so (the authPaths plugin of src/server/authPaths.ts);
		// the handlers of the allowed ones not yet added are 404 too. The rate limit comes first, as onRequest runs it before
		// the plugins' (authPaths') own.
		if strings.HasPrefix(r.URL.Path, "/api/auth/") {
			if !s.rateLimit(w, r) {
				return
			}
			if !auth.PathAllowed(r.Method, r.URL.Path, s.config.LocalLogin, s.config.DemoLogin, s.config.Mail != nil) {
				refuse(w, http.StatusNotFound, "notFound")
				return
			}
			switch r.Method + " " + r.URL.Path {
			case "GET /api/auth/get-session":
				s.getSession(w, r)
			case "POST /api/auth/sign-out":
				s.signOut(w, r)
			case "POST /api/auth/sign-in/local":
				s.localLogin(w, r)
			case "POST /api/auth/sign-in/demo":
				s.demoLogin(w, r)
			case "POST /api/auth/sign-in/social":
				s.signInSocial(w, r)
			case "GET /api/auth/callback/github":
				s.oauthCallback(w, r, auth.ProviderGitHub)
			case "POST /api/auth/sign-up/email":
				s.signUpEmail(w, r)
			case "POST /api/auth/sign-in/email":
				s.signInEmail(w, r)
			case "POST /api/auth/send-verification-email":
				s.sendVerificationEmail(w, r)
			case "POST /api/auth/confirm-email":
				s.confirmEmail(w, r)
			case "POST /api/auth/request-password-reset":
				s.requestPasswordReset(w, r)
			case "POST /api/auth/reset-password":
				s.resetPassword(w, r)
			case "POST /api/auth/change-password":
				s.changePassword(w, r)
			default:
				refuse(w, http.StatusNotFound, "notFound") // PathAllowed has let through only the cases above.
			}
			return
		}
		allow, ok := routes[r.URL.Path]
		if !ok {
			refuse(w, http.StatusNotFound, "notFound")
			return
		}
		// Unlike the others, this route looks at its setting before the method.
		if r.URL.Path == "/api/unsubscribe" && s.config.Mail == nil {
			refuse(w, http.StatusNotFound, "notFound")
			return
		}
		if !methods(w, r, allow...) {
			return
		}
		switch r.URL.Path {
		case "/api/health":
			s.health(w, r)
		case "/api/workspace":
			s.workspace(w, r)
		case "/api/account/signout-everywhere":
			s.signOutEverywhere(w, r)
		case "/api/demo/reset":
			s.demoReset(w, r)
		case "/api/account/weekly-report":
			s.reportSetting(w, r)
		case reportsPath:
			s.sendReports(w, r)
		case "/api/unsubscribe":
			s.unsubscribe(w, r)
		default:
			s.records(w, r)
		}
	}))
}

// The headers next.config.mjs sends with the Next.js answers of /api paths. Every answer of this handler carries them
// too, so the two backends answer with the same headers whether or not Vercel adds next.config.mjs's to a rewrite.
var securityHeaders = [...][2]string{
	{"X-Frame-Options", "DENY"},
	{"X-Content-Type-Options", "nosniff"},
	{"Referrer-Policy", "strict-origin-when-cross-origin"},
	{"Permissions-Policy", "camera=(), microphone=(), geolocation=()"},
	{"Content-Security-Policy", "frame-ancestors 'none'; base-uri 'self'; object-src 'none'"},
}

// A pointer, not a HandlerFunc, so that handlers can be compared.
type secured struct{ next http.Handler }

func withSecurityHeaders(next http.Handler) http.Handler { return &secured{next} }

func (s *secured) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	header := w.Header()
	for _, pair := range securityHeaders {
		header.Set(pair[0], pair[1])
	}
	s.next.ServeHTTP(w, r)
}

// reply writes every JSON answer as reply in src/server/response.ts does: JSON.stringify's bytes (& < > as they are)
// and a newline, not kept by any cache, varying with the cookie.
func reply(w http.ResponseWriter, status int, value any) {
	var body bytes.Buffer
	encoder := json.NewEncoder(&body)
	encoder.SetEscapeHTML(false)
	_ = encoder.Encode(value)
	header := w.Header()
	header.Set("Content-Type", "application/json; charset=utf-8")
	header.Set("Cache-Control", "private, no-store")
	header.Set("Vary", "Cookie")
	w.WriteHeader(status)
	_, _ = w.Write(body.Bytes())
}

// Refuse answers a refused request with the key, one of the app's `errors` messages, as refuse in src/server/response.ts.
func Refuse(w http.ResponseWriter, status int, key string) {
	reply(w, status, map[string]string{"error": key})
}

func refuse(w http.ResponseWriter, status int, key string) { Refuse(w, status, key) }

// methods answers a method the path does not serve with 405 methodNotAllowed and the Allow header (methodNotAllowed in
// src/server/response.ts), and reports whether r's method is served.
func methods(w http.ResponseWriter, r *http.Request, allow ...string) bool {
	for _, method := range allow {
		if r.Method == method {
			return true
		}
	}
	w.Header().Set("Allow", strings.Join(allow, ", "))
	refuse(w, http.StatusMethodNotAllowed, "methodNotAllowed")
	return false
}

// header is the request's header name as the Fetch API's Headers.get reads it: every value, joined with ", ".
func header(r *http.Request, name string) string {
	return strings.Join(r.Header.Values(name), ", ")
}

func (s *server) now() time.Time {
	if s.config.Now != nil {
		return s.config.Now()
	}
	return time.Now()
}

// loginReady reports whether the login settings are there (readLoginSettings is not null).
func (s *server) loginReady() bool {
	return s.config.BaseURL != nil
}

func (s *server) secure() bool {
	return s.config.BaseURL != nil && s.config.BaseURL.Scheme == "https"
}

// NotFound answers every request with 404 notFound, as New answers a path it does not serve. The Vercel function
// answers so while the comparison is off.
func NotFound() http.Handler {
	return withSecurityHeaders(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		refuse(w, http.StatusNotFound, "notFound")
	}))
}
