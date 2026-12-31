package session

import (
	"strconv"
	"strings"
)

// Cookie is one of Better Auth's cookies with its attributes, as getCookies of better-auth/dist/cookies/index.mjs makes
// them for typle-r's settings (src/server/betterAuth.ts): Path=/, HttpOnly, SameSite=Lax, and Secure with the __Secure-
// prefix when AUTH_URL is HTTPS. MaxAge is nil for a cookie of the browser's session.
type Cookie struct {
	Name     string
	Path     string
	MaxAge   *int
	HTTPOnly bool
	Secure   bool
	SameSite string
}

// sessionSeconds is typle-r's session.expiresIn (MONTH_SECONDS): a login lasts 30 days, and so does its cookie.
const sessionSeconds = 30 * 24 * 60 * 60

// Cookies are Better Auth's session_token cookie (30 days), its session_data cookie (the cookie cache, cacheSeconds:
// session.cookieCache.maxAge, COOKIE_CACHE_SECONDS) and its dont_remember cookie (no Max-Age).
func Cookies(secure bool, cacheSeconds int) (token, data, dontRemember Cookie) {
	prefix := ""
	if secure {
		prefix = "__Secure-"
	}
	cookie := func(name string, maxAge *int) Cookie {
		return Cookie{Name: prefix + "better-auth." + name, Path: "/", MaxAge: maxAge, HTTPOnly: true, Secure: secure, SameSite: "Lax"}
	}
	month := sessionSeconds
	return cookie("session_token", &month), cookie("session_data", &cacheSeconds), cookie("dont_remember", nil)
}

// SignupCookie is the cookie of the email login that names the account a browser signed up (signupCookie of
// src/server/emailLogin.ts), as long as the link sent for it is valid: a day.
func SignupCookie(secure bool) Cookie {
	token, _, _ := Cookies(secure, 0)
	day := 24 * 60 * 60
	token.Name, token.MaxAge = strings.TrimSuffix(token.Name, "session_token")+"signup", &day
	return token
}

// SetCookie is the Set-Cookie value that sets c to value, as better-call's serializeCookieValue writes it: Max-Age,
// Path, HttpOnly, Secure, SameSite in that order. value is written as it is: it must already be what the cookie carries
// (Sign's value, or a session_data value, which is base64url and so the same once encodeURIComponent has seen it).
func SetCookie(c Cookie, value string) string {
	return serialize(c, value, c.MaxAge)
}

// Expire is the Set-Cookie value that removes c, as expireCookie writes it: empty, with Max-Age=0 and its attributes.
func Expire(c Cookie) string {
	zero := 0
	return serialize(c, "", &zero)
}

func serialize(c Cookie, value string, maxAge *int) string {
	s := c.Name + "=" + value
	if maxAge != nil && *maxAge >= 0 {
		s += "; Max-Age=" + strconv.Itoa(*maxAge)
	}
	if c.Path != "" {
		s += "; Path=" + c.Path
	}
	if c.HTTPOnly {
		s += "; HttpOnly"
	}
	if c.Secure {
		s += "; Secure"
	}
	if c.SameSite != "" {
		s += "; SameSite=" + c.SameSite
	}
	return s
}
