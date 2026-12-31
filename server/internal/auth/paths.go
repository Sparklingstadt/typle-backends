// Package auth is the pure logic of the logins that the Go backend answers under /api/auth, as typle-r's Better Auth
// setup (src/server/betterAuth.ts, src/server/authPaths.ts) does it. It has no HTTP handlers: package web serves them.
package auth

import (
	"strconv"
	"strings"
)

const (
	basePath      = "/api/auth"
	localLogin    = "/sign-in/local"
	demoLoginPath = "/sign-in/demo"
)

// allowed is each path the logins use, by its method, as ALLOWED of src/server/authPaths.ts.
var allowed = map[string]bool{
	"GET /get-session":     true,
	"POST /sign-out":       true,
	"POST /sign-in/social": true,
	"GET /callback/github": true,
}

// emailLogin is EMAIL_LOGIN of src/server/authPaths.ts: the paths of the email login, answered only when it is on.
var emailLogin = map[string]bool{
	"POST /sign-up/email":           true,
	"POST /sign-in/email":           true,
	"POST /send-verification-email": true,
	"POST /confirm-email":           true,
	"POST /request-password-reset":  true,
	"POST /reset-password":          true,
	"POST /change-password":         true,
}

// PathAllowed reports whether method and path (the URL's, as received) are one /api/auth answers: authPathAllowed of
// src/server/authPaths.ts. Every other one answers 404 notFound.
func PathAllowed(method, path string, localLoginOn, demoLoginOn, emailLoginOn bool) bool {
	rest, ok := strings.CutPrefix(path, basePath+"/")
	if !ok {
		return false
	}
	path = "/" + rest
	if method == "POST" && path == localLogin {
		return localLoginOn
	}
	if method == "POST" && path == demoLoginPath {
		return demoLoginOn
	}
	if emailLogin[method+" "+path] {
		return emailLoginOn
	}
	return allowed[method+" "+path]
}

// CookieCacheSeconds is how long the cookie cache serves a session without asking the database: 300, which
// COOKIE_CACHE_SECONDS may only shorten. A value that is not a whole number of seconds from 1 to 300 is ignored
// (cookieCacheSeconds of src/server/betterAuth.ts).
func CookieCacheSeconds(value string) int {
	if value == "" {
		return 300
	}
	for _, c := range value {
		if c < '0' || c > '9' {
			return 300
		}
	}
	seconds, err := strconv.Atoi(value)
	if err != nil || seconds < 1 || seconds > 300 {
		return 300
	}
	return seconds
}

// OAuthClient is the client ID and secret of an OAuth provider (the GitHub login).
type OAuthClient struct{ ID, Secret string }

// GitHubEndpoints are the URLs of the GitHub login, replaced by the tests.
type GitHubEndpoints struct{ Authorize, Token, User string }

// DefaultGitHubEndpoints are GitHub's own.
func DefaultGitHubEndpoints() GitHubEndpoints {
	return GitHubEndpoints{
		Authorize: "https://github.com/login/oauth/authorize",
		Token:     "https://github.com/login/oauth/access_token",
		User:      "https://api.github.com/user",
	}
}
