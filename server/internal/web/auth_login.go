package web

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// crossSiteBlocked is BASE_ERROR_CODES.CROSS_SITE_NAVIGATION_LOGIN_BLOCKED of @better-auth/core/error.
const crossSiteBlocked = `{"message":"Cross-site navigation login blocked. This request appears to be a CSRF attack.","code":"CROSS_SITE_NAVIGATION_LOGIN_BLOCKED"}`

// formCsrf is formCsrfMiddleware (validateFormCsrf of better-auth/dist/api/middlewares/origin-check.mjs), which guards
// the logins that need no session to ride on:
//
//   - with a Cookie header, the origin is checked as for any write (validateOrigin);
//   - with Sec-Fetch-Site, -Mode or -Dest, a cross-site navigation is refused with 403, and any other request has its
//     origin checked even without a cookie;
//   - with only an Origin or a Referer, the origin is checked;
//   - with none of them (a script that is no browser) it goes through.
//
// It answers the request, with the APIError's body, unless it returns true.
func (s *server) formCsrf(w http.ResponseWriter, r *http.Request) bool {
	if _, hasCookie := r.Header["Cookie"]; hasCookie {
		return s.checkOrigin(w, r, false)
	}
	site, mode, dest := header(r, "Sec-Fetch-Site"), header(r, "Sec-Fetch-Mode"), header(r, "Sec-Fetch-Dest")
	if strings.TrimSpace(site) != "" || strings.TrimSpace(mode) != "" || strings.TrimSpace(dest) != "" {
		if site == "cross-site" && mode == "navigate" {
			(&authAnswer{}).write(w, http.StatusForbidden, crossSiteBlocked)
			return false
		}
		return s.checkOrigin(w, r, true)
	}
	if header(r, "Origin") != "" || header(r, "Referer") != "" {
		return s.checkOrigin(w, r, true)
	}
	return true
}

// rateLimit is onRequestRateLimit of better-auth/dist/api/rate-limiter/index.mjs, which runs on every /api/auth request
// before anything else does. It is on only when NODE_ENV is production (rateLimit.enabled's default). A request over its
// limit is answered 429 with Better Auth's body and X-Retry-After; the function reports whether the request goes on.
func (s *server) rateLimit(w http.ResponseWriter, r *http.Request) bool {
	if s.config.NodeEnv != "production" {
		return true
	}
	// normalizePathname: below the base path, without trailing slashes.
	path := strings.TrimRight(strings.TrimPrefix(r.URL.Path, "/api/auth"), "/")
	if path == "" {
		path = "/"
	}
	ok, retryAfter := s.limiter.Allow(path, auth.ClientIP(header(r, "X-Forwarded-For")))
	if ok {
		return true
	}
	h := w.Header()
	h.Set("Content-Type", "application/json")
	h.Set("X-Retry-After", strconv.Itoa(retryAfter))
	w.WriteHeader(http.StatusTooManyRequests)
	_, _ = w.Write([]byte(`{"message":"Too many requests. Please try again later."}`))
	return false
}

// sessionAddress is the ipAddress a new session records: getIP of the request's headers, "" when none can be trusted
// (createSession of the internal adapter), and 127.0.0.1 in development and test.
func (s *server) sessionAddress(r *http.Request) string {
	if ip := auth.ClientIP(header(r, "X-Forwarded-For")); ip != "" {
		return ip
	}
	switch s.config.NodeEnv {
	case "dev", "development", "test":
		return "127.0.0.1"
	}
	return ""
}

// signIn is the endpoint of the logins that need no provider (localLogin and demoLogin of src/server): after the body
// and originCheckMiddleware (authPost), and formCsrfMiddleware, it finds the user or makes it (email_verified, its address made up by accountEmail; created is
// called then, if not nil), starts a session of lifetime and sets the cookies as setSessionCookie does, and answers
// { user: { id, name, image } }. A failure of the database or of created is recorded under operation and answered as
// better-call answers an error that is no APIError: 500 without a body.
func (s *server) signIn(w http.ResponseWriter, r *http.Request, user auth.User, lifetime time.Duration, operation string,
	created func(context.Context) error) {
	// The body and originCheckMiddleware come first (authPost), as Better Auth's router runs them before the endpoint's
	// own middleware. The endpoints have no body schema: whatever JSON parses is taken.
	if !s.authReady(w, r) {
		return
	}
	if _, ok := s.authPost(w, r); !ok || !s.formCsrf(w, r) {
		return
	}
	failed := func(err error) {
		s.report(r, err, operation)
		w.WriteHeader(http.StatusInternalServerError)
	}
	if s.config.Store == nil {
		failed(errNoSessions)
		return
	}
	ctx := r.Context()
	row, found, err := s.config.Store.FindUser(ctx, user.ID)
	if err != nil {
		failed(err)
		return
	}
	if !found {
		image := user.Image
		row, err = s.config.Store.CreateUser(ctx, session.UserRow{ID: user.ID, Name: user.Name, Email: auth.AccountEmail(user.ID),
			EmailVerified: true, Image: &image})
		if err != nil {
			// A request that came in at the same time may have made the user first: it is then the one to call created.
			var raced bool
			if row, raced, _ = s.config.Store.FindUser(ctx, user.ID); !raced {
				failed(err)
				return
			}
		} else if created != nil {
			if err := created(ctx); err != nil {
				failed(err)
				return
			}
		}
	}

	now := s.now()
	started, err := s.config.Store.CreateSession(ctx, user.ID, now.Add(lifetime), s.sessionAddress(r), header(r, "User-Agent"))
	if err != nil {
		failed(err)
		return
	}

	var answer authAnswer
	if err := s.setSessionCookies(r, &answer, started, row, now); err != nil {
		failed(err)
		return
	}

	image := ""
	if row.Image != nil {
		image = *row.Image
	}
	var body bytes.Buffer
	encoder := json.NewEncoder(&body)
	encoder.SetEscapeHTML(false)
	_ = encoder.Encode(map[string]any{"user": struct {
		ID    string `json:"id"`
		Name  string `json:"name"`
		Image string `json:"image"`
	}{row.ID, row.Name, image}})
	answer.write(w, http.StatusOK, strings.TrimSuffix(body.String(), "\n"))
}

// setSessionCookies sets the cookies of a session that was just made, as setSessionCookie (better-auth/dist/cookies)
// does: the signed token, lasting as the login does unless the browser was not to remember (dont_remember), when it
// ends with the browser, the dont_remember cookie is set again and the cache has no Max-Age (60 s); then the cache of
// the session and its user.
func (s *server) setSessionCookies(r *http.Request, answer *authAnswer, started session.SessionRow, user session.UserRow, now time.Time) error {
	_, _, dontCookie := session.Cookies(s.secure(), s.config.CookieCacheSeconds)
	_, dontRemember := s.signedCookie(r, dontCookie.Name)
	return s.setSessionCookiesAs(r, answer, started, user, now, !dontRemember)
}

// setSessionCookiesAs is setSessionCookies for a login that says itself whether the browser is to remember it
// (rememberMe of sign-in/email); a dont_remember cookie of an earlier login is removed when it is.
func (s *server) setSessionCookiesAs(r *http.Request, answer *authAnswer, started session.SessionRow, user session.UserRow, now time.Time, remember bool) error {
	tokenCookie, dataCookie, dontCookie := session.Cookies(s.secure(), s.config.CookieCacheSeconds)
	dontRemember := !remember
	cacheAge := time.Duration(s.config.CookieCacheSeconds) * time.Second
	if dontRemember {
		tokenCookie.MaxAge, dataCookie.MaxAge, cacheAge = nil, nil, 0
	}
	answer.set(session.SetCookie(tokenCookie, session.Sign(started.Token, s.config.Secret)))
	if dontRemember {
		answer.set(session.SetCookie(dontCookie, session.Sign("true", s.config.Secret)))
	} else if _, had := s.signedCookie(r, dontCookie.Name); had {
		answer.set(session.Expire(dontCookie))
	}
	cache, err := session.EncodeCache(session.CachePayload{Session: started, User: user}, s.config.Secret, cacheAge, now)
	if err != nil {
		return err
	}
	answer.set(session.SetCookie(dataCookie, cache))
	return nil
}
