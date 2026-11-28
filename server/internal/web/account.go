package web

import (
	"errors"
	"net/http"
	"strings"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// Who a request is signed in as, as signedIn of src/server/account.ts tells it: the Better Auth session its cookie names.

// demoAccountID is the shared demo account's ID (src/server/demoLogin.ts). Its sessions stop working when its login is
// turned off (DEMO_LOGIN), not only new logins.
const demoAccountID = "demo:shared"

// cookieValue is the value of the first cookie named name in the Cookie header, as better-call's parseCookies reads it:
// the first pair with that name wins, and a value that starts with a double quote loses its first and last character.
// The value is not decoded here (session.Token does).
func cookieValue(r *http.Request, name string) (string, bool) {
	for _, part := range strings.Split(header(r, "Cookie"), ";") {
		key, value, ok := strings.Cut(part, "=")
		if !ok || strings.TrimSpace(key) != name {
			continue
		}
		value = strings.TrimSpace(value)
		if strings.HasPrefix(value, `"`) {
			value = value[1:max(1, len(value)-1)]
		}
		return value, true
	}
	return "", false
}

var (
	// errNoSecret is a server set up without BETTER_AUTH_SECRET, with which Better Auth cannot start in typle-r either.
	errNoSecret = errors.New("BETTER_AUTH_SECRET is not set")
	// errNoSessions is a server set up without a database to read the sessions from.
	errNoSessions = errors.New("no database to read the session from")
)

// signedIn is signedIn of src/server/account.ts, for a request that reads or changes the account's data: loginRequired
// without a session cookie, with one whose signature does not check out, or with one of no session or an expired one;
// databaseUnavailable when the session cannot be read (also without the secret, as Better Auth then fails to start), as
// the data cannot be either. No cookie is set or removed: typle-r reads the session through auth.api.getSession, whose
// cookies do not reach the answer. Unless fresh, a session_data cookie (Better Auth's cookie cache) of the same token
// that checks out answers without the session row, as getSession answers from it until it ends; so a session deleted by
// signing out of every device still opens the data for up to COOKIE_CACHE_SECONDS. fresh reads the row (getSession with
// disableCookieCache), for what a revoked session must not do. The demo account is refused without DEMO_LOGIN either
// way. It answers the request unless it returns true.
func (s *server) signedIn(w http.ResponseWriter, r *http.Request, fresh bool) (session.Session, bool) {
	if s.config.Secret == "" {
		s.report(r, errNoSecret, "session.check")
		refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
		return session.Session{}, false
	}
	value, ok := cookieValue(r, session.CookieName(s.secure()))
	token, signed := session.Token(value, s.config.Secret)
	if !ok || !signed {
		refuse(w, http.StatusUnauthorized, "loginRequired")
		return session.Session{}, false
	}
	if s.config.Store == nil {
		s.report(r, errNoSessions, "session.check")
		refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
		return session.Session{}, false
	}
	user, found := s.cachedUser(r, token, fresh)
	if !found {
		var err error
		user, found, err = s.config.Store.SessionUser(r.Context(), token, s.now())
		if err != nil {
			s.report(r, err, "session.check")
			refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
			return session.Session{}, false
		}
	}
	if !found || (user.Sub == demoAccountID && !s.config.DemoLogin) {
		refuse(w, http.StatusUnauthorized, "loginRequired")
		return session.Session{}, false
	}
	return user, true
}

// cachedUser is the user of the request's session_data cookie, as getSession reads it before the session row: unless
// fresh, the cookie (the first of its name; a value split into .0, .1, ... is not read) must check out under the secret
// (session.DecodeCache), not have ended, and be of the session whose token the session_token cookie names.
func (s *server) cachedUser(r *http.Request, token string, fresh bool) (session.Session, bool) {
	if fresh {
		return session.Session{}, false
	}
	_, data, _ := session.Cookies(s.secure(), s.config.CookieCacheSeconds)
	value, ok := cookieValue(r, data.Name)
	if !ok {
		return session.Session{}, false
	}
	cached, ok := session.DecodeCache(value, s.config.Secret, s.now())
	if !ok || cached.Session.Token != token {
		return session.Session{}, false
	}
	image := ""
	if cached.User.Image != nil {
		image = *cached.User.Image
	}
	return session.Session{Sub: cached.User.ID, Name: cached.User.Name, Image: image}, true
}
