package web

import (
	"net/http"
	"net/url"
	"strings"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// normalizedOrigin is the origin of an http(s) URL as new URL(raw).origin writes it: lower case, without the default
// port; "" for a text that is no such URL (a relative path, another scheme, no host).
func normalizedOrigin(raw string) string {
	u, err := url.Parse(raw)
	if err != nil || u.Host == "" {
		return ""
	}
	scheme, host := strings.ToLower(u.Scheme), strings.ToLower(u.Hostname())
	if scheme != "http" && scheme != "https" || host == "" {
		return ""
	}
	if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	if port := u.Port(); port != "" && !(scheme == "http" && port == "80") && !(scheme == "https" && port == "443") {
		host += ":" + port
	}
	return scheme + "://" + host
}

// validateOrigin is validateOrigin of better-auth/dist/api/middlewares/origin-check.mjs for a write, with AUTH_URL's
// origin as the only trusted origin (trustedOrigins in src/server/betterAuth.ts). A request without a Cookie header is
// not checked (it has no login to ride on); one with it must come from a trusted origin, read from Origin, or from
// Referer when there is no Origin. A "null" Origin of a same-origin page (Sec-Fetch-Site) stands for the request's own
// origin. It answers the request, with the APIError's body, unless it returns true.
func (s *server) validateOrigin(w http.ResponseWriter, r *http.Request) bool {
	return s.checkOrigin(w, r, false)
}

// checkOrigin is validateOrigin(ctx, forceValidate): with force the origin is checked without a Cookie header too, as
// validateFormCsrf asks of a request that a browser's fetch metadata or Origin says came from a page.
func (s *server) checkOrigin(w http.ResponseWriter, r *http.Request, force bool) bool {
	if _, hasCookie := r.Header["Cookie"]; !hasCookie && !force {
		return true
	}
	origin := header(r, "Origin")
	candidate := origin
	if candidate == "" {
		candidate = header(r, "Referer")
	}
	if origin == "null" && header(r, "Sec-Fetch-Site") == "same-origin" {
		// getBaseURL without a configured base: the origin of the request's own URL.
		scheme := "http"
		if r.TLS != nil || header(r, "X-Forwarded-Proto") == "https" {
			scheme = "https"
		}
		candidate = normalizedOrigin(scheme + "://" + r.Host)
	}
	if candidate == "" || candidate == "null" {
		(&authAnswer{}).write(w, http.StatusForbidden, missingOrigin)
		return false
	}
	if got := normalizedOrigin(candidate); got == "" || got != normalizedOrigin(s.config.BaseURL.String()) {
		(&authAnswer{}).write(w, http.StatusForbidden, invalidOrigin)
		return false
	}
	return true
}

// signOut is POST /api/auth/sign-out (better-auth/dist/api/routes/sign-out.mjs and the sign-out hook of sidRelogin in
// src/server/sidLogin.ts): the body is read and checked (authPost, signOutBodySchema), the origin is checked, the row of the session_token cookie is deleted (a database that fails
// is recorded and the sign-out goes on), and the login cookies are removed. typle-r's providers have no RP-initiated
// logout (disableProviderLogout), so the answer is {"success":true}, and the relogin cookie is left so that the next
// Sparklingstadt ID login asks for the password.
func (s *server) signOut(w http.ResponseWriter, r *http.Request) {
	if !s.authReady(w, r) {
		return
	}
	// The body, originCheckMiddleware (the origin, then body.callbackURL) and signOutBodySchema, in Better Auth's order.
	body, ok := s.authPost(w, r)
	if !ok || !validateSignOutBody(w, body) {
		return
	}
	var answer authAnswer
	tokenCookie, dataCookie, dontCookie := session.Cookies(s.secure(), s.config.CookieCacheSeconds)
	if token, signed := s.signedCookie(r, tokenCookie.Name); signed && s.config.Store != nil {
		if err := s.config.Store.DeleteSession(r.Context(), token); err != nil {
			s.report(r, err, "auth.sign-out")
		}
	}
	// deleteSessionCookie, which removes the cache's chunks once more as clean() does.
	answer.set(session.Expire(tokenCookie))
	answer.set(session.Expire(dataCookie))
	if _, hasData := cookieValue(r, dataCookie.Name); hasData {
		answer.set(session.Expire(dataCookie))
	}
	answer.set(session.Expire(dontCookie))
	answer.set(auth.ReloginSetCookie(s.secure()))
	answer.write(w, http.StatusOK, `{"success":true}`)
}
