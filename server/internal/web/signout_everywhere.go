package web

import (
	"net/http"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// signOutEverywhere is POST /api/account/signout-everywhere: answerSignOutEverywhere of src/server/accountApi.ts, with
// the relogin cookie of withSidRelogin (src/server/sidLogin.ts). It deletes every session of the account and removes
// this browser's cookies. It needs the app's own Origin (sameOrigin, not Better Auth's validateOrigin) and a session that
// is itself alive, and the cookies are kept when the sessions cannot be deleted, so that the user can try again.
// Another device may still read as signed in until its cookie cache (COOKIE_CACHE_SECONDS) runs out. The order is the
// design's: 503 without the login settings, 405 (answered by New before this), 403 from another origin, the session read
// from its row, 403 for the demo account, the deletion, then 204.
func (s *server) signOutEverywhere(w http.ResponseWriter, r *http.Request) {
	if !s.loginReady() {
		refuse(w, http.StatusServiceUnavailable, "authUnavailable")
		return
	}
	if !s.sameOrigin(r) {
		refuse(w, http.StatusForbidden, "forbiddenRequest")
		return
	}
	// Not from the cookie cache: a session that was revoked must not end the owner's other logins.
	user, ok := s.signedIn(w, r, true)
	if !ok {
		return
	}
	// The demo account is shared: ending its sessions would sign every other visitor out.
	if user.Sub == demoAccountID {
		refuse(w, http.StatusForbidden, "demoAccount")
		return
	}
	if err := s.config.Store.DeleteUserSessions(r.Context(), user.Sub); err != nil {
		s.report(r, err, "session.revoke")
		refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
		return
	}
	tokenCookie, dataCookie, _ := session.Cookies(s.secure(), s.config.CookieCacheSeconds)
	header := w.Header()
	header.Set("Cache-Control", "private, no-store")
	header.Set("Vary", "Cookie")
	header.Add("Set-Cookie", expiredCookie(tokenCookie))
	header.Add("Set-Cookie", expiredCookie(dataCookie))
	header.Add("Set-Cookie", reloginCookie(s.secure()))
	w.WriteHeader(http.StatusNoContent)
}

// expiredCookie is `expired` of accountApi.ts: a Set-Cookie value that removes the cookie from the browser.
func expiredCookie(c session.Cookie) string {
	value := c.Name + "=; Path=" + c.Path + "; Max-Age=0"
	if c.HTTPOnly {
		value += "; HttpOnly"
	}
	if c.Secure {
		value += "; Secure"
	}
	return value + "; SameSite=Lax"
}

// reloginCookie is the cookie withSidRelogin leaves after signing out of every device went through, written as it writes
// it (attributes in its order, Max-Age last), so that the next Sparklingstadt ID login asks for the password.
func reloginCookie(secure bool) string {
	value := auth.SIDReloginCookie + "=1; Path=/; HttpOnly; SameSite=Lax"
	if secure {
		value += "; Secure"
	}
	return value + "; Max-Age=2592000"
}
