package auth

import (
	"math"
	"net/netip"
	"strings"
	"sync"
	"time"
)

// Limiter is Better Auth's rate limiter with the in-memory storage (better-auth/dist/api/rate-limiter/index.mjs), with
// typle-r's customRules (src/server/betterAuth.ts). It counts per client address and path; the rules are those of
// getDefaultSpecialRules, then the custom ones, which win.
type Limiter struct {
	now     func() time.Time
	mu      sync.Mutex
	entries map[string]entry
}

type entry struct {
	count       int
	lastRequest time.Time
}

type rule struct{ window, max int }

// maxEntries is MEMORY_STORE_MAX_ENTRIES: past it the oldest-made entries go.
const maxEntries = 100000

// NewLimiter is a limiter that counts by now's time.
func NewLimiter(now func() time.Time) *Limiter {
	return &Limiter{now: now, entries: map[string]entry{}}
}

// noTrustedIP is the address of the shared bucket a path has when no client address could be read.
const noTrustedIP = "no-trusted-ip"

// ruleFor is the rule of a path (the URL's path below /api/auth, as normalizePathname gives it): the default of 100
// requests in 10 s, then each special rule that Better Auth has (the first that matches), then typle-r's custom rule of
// the exact path.
func ruleFor(path string) rule {
	r := rule{window: 10, max: 100}
	switch {
	case strings.HasPrefix(path, "/sign-in"), strings.HasPrefix(path, "/sign-up"), strings.HasPrefix(path, "/change-password"),
		strings.HasPrefix(path, "/change-email"):
		r = rule{window: 10, max: 3}
	case path == "/request-password-reset", path == "/send-verification-email", strings.HasPrefix(path, "/forget-password"),
		path == "/email-otp/send-verification-otp", path == "/email-otp/request-password-reset":
		r = rule{window: 60, max: 3}
	}
	switch path {
	case "/sign-in/social":
		r = rule{window: 60, max: 100}
	case "/sign-in/demo":
		r = rule{window: 60, max: 20}
	case "/get-session":
		r = rule{window: 10, max: 1000}
	case "/sign-in/email", "/sign-up/email", "/send-verification-email", "/confirm-email", "/request-password-reset", "/reset-password",
		"/change-password":
		r = rule{window: 60, max: 30} // Only a ceiling: the email login has limits of its own in the database (email.go).
	}
	return r
}

// Allow counts a request of ip (ClientIP; "" when there is none) to path (below /api/auth, without a trailing slash)
// and reports whether it may go on. When it may not, retryAfter is the seconds to wait, as X-Retry-After says. As in
// decideConsume, each allowed request moves the window's start to now, a refused one does not.
func (l *Limiter) Allow(path, ip string) (ok bool, retryAfter int) {
	if ip == "" {
		ip = noTrustedIP
	}
	key := ip + "|" + path
	r := ruleFor(path)
	window := time.Duration(r.window) * time.Second
	now := l.now()

	l.mu.Lock()
	defer l.mu.Unlock()
	l.prune(now)
	e, found := l.entries[key]
	switch {
	case !found || now.Sub(e.lastRequest) >= window:
		l.entries[key] = entry{count: 1, lastRequest: now}
		return true, 0
	case e.count >= r.max:
		return false, int(math.Ceil(float64(e.lastRequest.Add(window).Sub(now)) / float64(time.Second)))
	}
	l.entries[key] = entry{count: e.count + 1, lastRequest: now}
	return true, 0
}

// prune keeps the map from growing without end, as pruneMemoryStore does: past maxEntries the entries whose window is
// over go, then others. (An entry whose window is over counts as none, so dropping it changes no answer.)
func (l *Limiter) prune(now time.Time) {
	if len(l.entries) <= maxEntries {
		return
	}
	for key, e := range l.entries {
		if now.Sub(e.lastRequest) >= time.Duration(ruleForKey(key).window)*time.Second {
			delete(l.entries, key)
		}
	}
	for key := range l.entries {
		if len(l.entries) <= maxEntries {
			break
		}
		delete(l.entries, key)
	}
}

func ruleForKey(key string) rule {
	_, path, _ := strings.Cut(key, "|")
	return ruleFor(path)
}

// ClientIP is the address getIP of @better-auth/core/dist/utils/ip.mjs reads from an X-Forwarded-For value when no
// trusted proxy is set: only a value of one valid address is trusted (a chain may be forged at its left), written as
// normalizeIP does (an IPv4-mapped IPv6 address as IPv4, other IPv6 addresses in full, to their /64). "" when there is
// none.
func ClientIP(forwardedFor string) string {
	var ips []string
	for _, part := range strings.Split(forwardedFor, ",") {
		if part = strings.TrimSpace(part); part != "" {
			ips = append(ips, part)
		}
	}
	if len(ips) != 1 {
		return ""
	}
	addr, err := netip.ParseAddr(ips[0])
	if err != nil || addr.Zone() != "" {
		return ""
	}
	if addr.Is4() {
		return addr.String()
	}
	if addr.Is4In6() {
		return addr.Unmap().String()
	}
	b := addr.As16()
	var out strings.Builder
	for i := 0; i < 8; i++ {
		if i > 0 {
			out.WriteByte(':')
		}
		group := uint16(b[2*i])<<8 | uint16(b[2*i+1])
		if i >= 4 { // The /64 subnet: the last four groups are zeros.
			group = 0
		}
		out.WriteString(hex4(group))
	}
	return out.String()
}

func hex4(v uint16) string {
	const digits = "0123456789abcdef"
	return string([]byte{digits[v>>12], digits[v>>8&15], digits[v>>4&15], digits[v&15]})
}
