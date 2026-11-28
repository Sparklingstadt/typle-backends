package web

import (
	"net/http"
	"strings"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// The /api/auth paths answer as Better Auth 1.7.28 does in typle-r (src/server/betterAuth.ts), whose JSON is
// JSON.stringify's without a newline, as better-call writes it, and whose cookies are the ones session.Cookies names.

// authAnswer is what an /api/auth endpoint answers: a status and JSON, with the Set-Cookie values the endpoint set, in
// the order it set them. Better Auth keeps the cookies of an endpoint that throws an APIError too.
type authAnswer struct {
	cookies []string
}

func (a *authAnswer) set(cookie string) { a.cookies = append(a.cookies, cookie) }

// remove drops what an earlier call set for the cookie named name, as expireCookie does (removeSetCookieEntries) before
// it sets the removal.
func (a *authAnswer) remove(name string) {
	kept := a.cookies[:0]
	for _, c := range a.cookies {
		if !strings.HasPrefix(c, name+"=") {
			kept = append(kept, c)
		}
	}
	a.cookies = kept
}

func (a *authAnswer) write(w http.ResponseWriter, status int, body string) {
	header := w.Header()
	for _, c := range a.cookies {
		header.Add("Set-Cookie", c)
	}
	header.Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write([]byte(body))
}

// Better Auth's APIError bodies, as { message, code } of BASE_ERROR_CODES (@better-auth/core/error).
const (
	failedToGetSession = `{"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}`
	invalidOrigin      = `{"message":"Invalid origin","code":"INVALID_ORIGIN"}`
	missingOrigin      = `{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}`
)

// authReady reports whether Better Auth could have started: it needs BETTER_AUTH_SECRET and AUTH_URL, or importing
// src/server/betterAuth.ts throws. When not, the request is a 500 without a body, as better-call answers an error that
// is not an APIError.
func (s *server) authReady(w http.ResponseWriter, r *http.Request) bool {
	if s.config.Secret == "" || s.config.BaseURL == nil {
		s.report(r, errNoSecret, "auth.start")
		w.WriteHeader(http.StatusInternalServerError)
		return false
	}
	return true
}

// signedCookie is the token of a signed cookie of the request (ctx.getSignedCookie): ok is false when the cookie is
// not there or its signature does not check out.
func (s *server) signedCookie(r *http.Request, name string) (string, bool) {
	value, ok := cookieValue(r, name)
	if !ok {
		return "", false
	}
	return session.Token(value, s.config.Secret)
}

// queryFlag is a z.coerce.boolean() query value, as getSessionQuerySchema reads disableCookieCache and disableRefresh:
// true for any text but the empty one (so "false" is true), the last of a repeated name read.
func queryFlag(r *http.Request, name string) bool {
	values := r.URL.Query()[name]
	return len(values) > 0 && values[len(values)-1] != ""
}

// getSession is GET /api/auth/get-session (better-auth/dist/api/routes/session.mjs, with typle-r's settings: the
// cookie cache on with the compact strategy, no cookieRefreshCache, and disableSessionRefresh, so that a login is never
// extended). It answers { session, user } or null, always with 200 unless the database fails:
//
//   - no session_token cookie, or one whose signature does not check out: null;
//   - a session_data cookie that checks out, is of this token and has not ended: its rows, without the database (unless
//     the query says disableCookieCache); one that does not is removed, and the rows are read;
//   - no row, or one that ended before now: the login cookies are removed and null is answered; an ended row is deleted;
//   - a row: its rows are answered and a new session_data is set (not for a browser that was not to remember, which has
//     the dont_remember cookie, nor with disableRefresh in the query).
//
// The demo account is answered like anyone: only the routes of the account's data refuse it without DEMO_LOGIN.
func (s *server) getSession(w http.ResponseWriter, r *http.Request) {
	header := w.Header()
	header.Set("Cache-Control", "no-store")
	header.Set("Pragma", "no-cache")
	if !s.authReady(w, r) {
		return
	}
	var answer authAnswer
	token, signed := s.signedCookie(r, session.CookieName(s.secure()))
	if !signed {
		answer.write(w, http.StatusOK, "null")
		return
	}
	tokenCookie, dataCookie, dontCookie := session.Cookies(s.secure(), s.config.CookieCacheSeconds)
	failed := func(err error) {
		s.report(r, err, "auth.get-session")
		answer.write(w, http.StatusInternalServerError, failedToGetSession)
	}

	now := s.now()
	data, hasData := cookieValue(r, dataCookie.Name)
	if data != "" && !queryFlag(r, "disableCookieCache") {
		cached, ok := session.DecodeCache(data, s.config.Secret, now)
		if ok && cached.Session.Token == token {
			body, err := session.Output(cached)
			if err != nil {
				failed(err)
				return
			}
			answer.write(w, http.StatusOK, body)
			return
		}
		answer.set(session.Expire(dataCookie))
	}

	if s.config.Store == nil {
		failed(errNoSessions)
		return
	}
	row, user, found, err := s.config.Store.FindSession(r.Context(), token)
	if err != nil {
		failed(err)
		return
	}
	if !found || row.ExpiresAt.Before(now) {
		// deleteSessionCookie: the cache's chunks (the one cookie here) are removed once more, as clean() does.
		answer.remove(dataCookie.Name)
		answer.set(session.Expire(tokenCookie))
		answer.set(session.Expire(dataCookie))
		if hasData {
			answer.set(session.Expire(dataCookie))
		}
		answer.set(session.Expire(dontCookie))
		if found {
			if err := s.config.Store.DeleteSession(r.Context(), row.Token); err != nil {
				failed(err)
				return
			}
		}
		answer.write(w, http.StatusOK, "null")
		return
	}

	payload := session.CachePayload{Session: row, User: user}
	body, err := session.Output(payload)
	if err != nil {
		failed(err)
		return
	}
	if _, dontRemember := s.signedCookie(r, dontCookie.Name); !dontRemember && !queryFlag(r, "disableRefresh") {
		cache, err := session.EncodeCache(payload, s.config.Secret, time.Duration(s.config.CookieCacheSeconds)*time.Second, now)
		if err != nil {
			failed(err)
			return
		}
		answer.set(session.SetCookie(dataCookie, cache))
	}
	answer.write(w, http.StatusOK, body)
}
