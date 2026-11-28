package auth

import "github.com/sparklingstadt/typle-backends/server/internal/session"

// SIDReloginCookie is SID_RELOGIN_COOKIE of src/server/sidLogin.ts: the cookie that makes the next Sparklingstadt ID
// login ask for the password (prompt=login). A sign-out that went through leaves it; a Sparklingstadt ID login that made
// a session removes it.
const SIDReloginCookie = "typle-sid-relogin"

// reloginMaxAge is RELOGIN_MAX_AGE: the longest a login lasts (30 days).
const reloginMaxAge = 30 * 24 * 3600

// reloginCookie is the cookie with reloginAttributes of sidLogin.ts: Path=/, HttpOnly, SameSite=Lax, and Secure when
// AUTH_URL is HTTPS. Its name has no __Secure- prefix.
func reloginCookie(secure bool, maxAge int) session.Cookie {
	return session.Cookie{Name: SIDReloginCookie, Path: "/", MaxAge: &maxAge, HTTPOnly: true, Secure: secure, SameSite: "Lax"}
}

// ReloginSetCookie is the Set-Cookie value that leaves the relogin cookie (typle-sid-relogin=1, for 30 days), as the
// sign-out hook of sidRelogin sets it.
func ReloginSetCookie(secure bool) string {
	return session.SetCookie(reloginCookie(secure, reloginMaxAge), "1")
}

// ReloginExpire is the Set-Cookie value that removes it (Max-Age=0), as the Sparklingstadt ID callback hook sets it.
func ReloginExpire(secure bool) string {
	return session.SetCookie(reloginCookie(secure, 0), "")
}
