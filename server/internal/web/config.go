package web

import (
	"net/url"
	"strings"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/mail"
)

// Login is the login settings of the environment.
type Login struct {
	// Secret is BETTER_AUTH_SECRET, with which Better Auth signs the session cookie; empty when it is not set.
	Secret string
	// BaseURL is the origin of AUTH_URL; nil when AUTH_URL is not an http or https URL with a host.
	BaseURL *url.URL
	// DemoLogin is whether the shared demo account's login is on (DEMO_LOGIN is exactly 1).
	DemoLogin bool
	// LocalLogin is whether the made-up login for development on this machine is on (LocalLoginAllowed).
	LocalLogin bool
	// GitHub is the GitHub login's client, nil unless AUTH_GITHUB_ID and AUTH_GITHUB_SECRET are both set (githubConfigured
	// of src/lib/githubLogin.ts).
	GitHub *auth.OAuthClient
	// CronSecret is CRON_SECRET, with which Vercel Cron calls /api/demo/reset.
	CronSecret string
	// CookieCacheSeconds is COOKIE_CACHE_SECONDS read by auth.CookieCacheSeconds.
	CookieCacheSeconds int
	// Mail sends the mails, nil unless RESEND_API_KEY and TYPLE_MAIL_FROM are both set (emailLoginConfigured of
	// src/lib/emailLogin.ts): without it there is no email login and no weekly report. TYPLE_RESEND_URL replaces Resend's
	// endpoint, and MailScope (TYPLE_MAIL_CAP_SCOPE) keeps the tests' count of the day's mails apart.
	Mail      *mail.Sender
	MailScope string
	// NodeEnv is NODE_ENV: Better Auth limits the rate of /api/auth requests only when it is "production".
	NodeEnv string
}

// LoginFromEnv reads the login settings as typle-r reads them: AUTH_URL as readLoginSettings of src/server/settings.ts
// (an http or https URL with a host, of which only the origin is used; otherwise the routes answer 503 authUnavailable),
// BETTER_AUTH_SECRET as betterAuthSettings of src/server/authUser.ts (trimmed), and DEMO_LOGIN as demoConfigured.
func LoginFromEnv(getenv func(string) string) Login {
	login := Login{Secret: strings.TrimSpace(getenv("BETTER_AUTH_SECRET")), DemoLogin: getenv("DEMO_LOGIN") == "1"}
	parsed, err := url.Parse(getenv("AUTH_URL"))
	if err == nil && (parsed.Scheme == "http" || parsed.Scheme == "https") && parsed.Hostname() != "" {
		login.BaseURL = &url.URL{Scheme: parsed.Scheme, Host: parsed.Host}
	}
	login.LocalLogin = LocalLoginAllowed(getenv, login.BaseURL)
	if id, secret := getenv("AUTH_GITHUB_ID"), getenv("AUTH_GITHUB_SECRET"); id != "" && secret != "" {
		login.GitHub = &auth.OAuthClient{ID: id, Secret: secret}
	}
	if key, from := getenv("RESEND_API_KEY"), getenv("TYPLE_MAIL_FROM"); key != "" && from != "" {
		login.Mail = &mail.Sender{Key: key, From: from, URL: getenv("TYPLE_RESEND_URL")}
	}
	login.MailScope = getenv("TYPLE_MAIL_CAP_SCOPE")
	login.CronSecret = getenv("CRON_SECRET")
	login.CookieCacheSeconds = auth.CookieCacheSeconds(getenv("COOKIE_CACHE_SECONDS"))
	login.NodeEnv = getenv("NODE_ENV")
	return login
}

// LocalLoginAllowed reports whether the local login may be on, as localLoginAllowed of src/server/settings.ts, with
// readLoginSettings's VERCEL check: LOCAL_DEVELOPMENT_LOGIN is 1, this is not Vercel, and base is plain http to this
// machine (localhost, 127.0.0.1 or [::1]) or to a private IPv4 address that LOCAL_DEVELOPMENT_LAN_HOST names exactly.
func LocalLoginAllowed(getenv func(string) string, base *url.URL) bool {
	if base == nil || getenv("VERCEL") == "1" || getenv("LOCAL_DEVELOPMENT_LOGIN") != "1" || base.Scheme != "http" {
		return false
	}
	host := strings.ToLower(base.Hostname())
	if host == "localhost" || host == "127.0.0.1" || host == "::1" {
		return true
	}
	octets := strings.Split(host, ".")
	if len(octets) != 4 {
		return false
	}
	var n [4]int
	for i, octet := range octets {
		if octet == "" || len(octet) > 3 || (len(octet) > 1 && octet[0] == '0') {
			return false
		}
		for _, c := range octet {
			if c < '0' || c > '9' {
				return false
			}
			n[i] = n[i]*10 + int(c-'0')
		}
		if n[i] > 255 {
			return false
		}
	}
	private := n[0] == 10 || (n[0] == 172 && n[1] >= 16 && n[1] <= 31) || (n[0] == 192 && n[1] == 168)
	return private && getenv("LOCAL_DEVELOPMENT_LAN_HOST") == host
}
