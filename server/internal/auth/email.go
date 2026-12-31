package auth

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"math"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf16"

	"github.com/sparklingstadt/typle-backends/server/internal/workspace"
)

// The login with an email address and a password: src/lib/emailLogin.ts, src/lib/returnPath.ts, the limits of
// src/server/limits.ts and the confirmation token of better-auth/dist/crypto/jwt.mjs.

const (
	// EmailAccountPrefix is ACCOUNT_PREFIX: what the account ID of this login starts with (email:<UUID>).
	EmailAccountPrefix = "email:"
	passwordMin        = 10
	// PasswordMax is PASSWORD_MAX, in UTF-16 code units as JavaScript's length counts.
	PasswordMax = 128
	// ConfirmLifetime is how long the link that confirms an address is valid (CONFIRM_SECONDS), and ResetLifetime the
	// one that sets a new password.
	ConfirmLifetime = 24 * time.Hour
	ResetLifetime   = 30 * time.Minute
	// EmailSession is how long a login lasts, and UnrememberedSession one made with rememberMe false.
	EmailSession        = 30 * 24 * time.Hour
	UnrememberedSession = 24 * time.Hour
)

// IsEmailAccount is isEmailAccount: whether an account is one of this login, the only ones with a password.
func IsEmailAccount(id string) bool { return strings.HasPrefix(id, EmailAccountPrefix) }

// NewEmailAccountID is a fresh account ID: the prefix and a random UUID (version 4).
func NewEmailAccountID() string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		panic(err) // The system's random source failing is not something a login can go on without.
	}
	b[6], b[8] = b[6]&0x0f|0x40, b[8]&0x3f|0x80
	h := hex.EncodeToString(b)
	return EmailAccountPrefix + h[:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:]
}

func jsLength(s string) int { return len(utf16.Encode([]rune(s))) }

// RealEmail is realEmail: the address text stands for, trimmed and lower-cased, or "" when it has no form of an address
// or is under .invalid.
func RealEmail(text string) string {
	email := workspace.LowerCase(trimJS(text))
	local, domain, ok := strings.Cut(email, "@")
	dot := strings.LastIndexByte(domain, '.')
	if !ok || local == "" || strings.Contains(domain, "@") || dot < 1 || dot == len(domain)-1 ||
		strings.ContainsFunc(email, jsSpace) || jsLength(email) > 254 || strings.HasSuffix(email, ".invalid") {
		return ""
	}
	return email
}

// zodEmail is the pattern of z.email(), which Better Auth holds an address to.
var zodEmail = regexp.MustCompile(`^(?:[A-Za-z0-9_'+\-]+\.)*[A-Za-z0-9_'+\-]*[A-Za-z0-9_+-]@(?:[A-Za-z0-9][A-Za-z0-9\-]*\.)+[A-Za-z]{2,}$`)

// ZodEmail reports whether z.email() accepts text.
func ZodEmail(text string) bool { return zodEmail.MatchString(text) }

// PasswordTooLong is whether password is over PasswordMax, which no password is checked past.
func PasswordTooLong(password string) bool { return jsLength(password) > PasswordMax }

// PasswordProblem is passwordProblem: whether password may not be set as a new one.
func PasswordProblem(password string) bool {
	letter, digit, symbol := false, false, false
	for _, c := range password {
		letter = letter || 'a' <= c && c <= 'z' || 'A' <= c && c <= 'Z'
		digit = digit || '0' <= c && c <= '9'
		symbol = symbol || unicode.IsPunct(c) || unicode.IsSymbol(c)
	}
	return jsLength(password) < passwordMin || PasswordTooLong(password) || !letter || !digit || !symbol
}

// home is where a login leads without a page to come back to.
const home = "/home"

// ReturnPath is returnPath: value when it is a path of this site, written as new URL writes it, and /home otherwise.
func ReturnPath(value string) string {
	if !strings.HasPrefix(value, "/") || strings.HasPrefix(value, "//") || strings.ContainsFunc(value, func(c rune) bool { return c <= 0x1f || c == 0x7f || c == '\\' }) {
		return home
	}
	rest, fragment, _ := strings.Cut(strings.TrimRight(value, " "), "#")
	rest, query, _ := strings.Cut(rest, "?")
	segments := []string{}
	parts := strings.Split(rest[1:], "/")
	for i, part := range parts {
		last := i == len(parts)-1
		switch strings.ReplaceAll(strings.ToLower(part), "%2e", ".") {
		case "..":
			if len(segments) > 0 {
				segments = segments[:len(segments)-1]
			}
			if last {
				segments = append(segments, "")
			}
		case ".":
			if last {
				segments = append(segments, "")
			}
		default:
			segments = append(segments, percentEncode(part, "\"#<>?^`{} "))
		}
	}
	path := "/" + strings.Join(segments, "/")
	if strings.HasPrefix(path, "//") {
		return home
	}
	if query != "" {
		path += "?" + percentEncode(query, "\"#<>' ")
	}
	if fragment != "" {
		path += "#" + percentEncode(fragment, "\"<>` ")
	}
	return path
}

// percentEncode escapes the characters of set and those outside ASCII, as the URL standard's percent-encode sets do.
func percentEncode(s, set string) string {
	const digits = "0123456789ABCDEF"
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		if c := s[i]; c >= 0x7f || strings.IndexByte(set, c) >= 0 {
			b.Write([]byte{'%', digits[c>>4], digits[c&15]})
		} else {
			b.WriteByte(c)
		}
	}
	return b.String()
}

// Limit is a limit of typle_auth_limits: Max hits in Window, after which the key is blocked for as long. Reserve is how
// many of Max this caller leaves to the others that count on the same key.
type Limit struct {
	Key     string
	Max     int
	Window  time.Duration
	Reserve int
}

// The limits of LIMITS.

func LoginFailEmail(email string) Limit {
	return Limit{Key: "login-fail:email:" + email, Max: 5, Window: 15 * time.Minute}
}
func LoginFailIP(ip string) Limit {
	return Limit{Key: "login-fail:ip:" + ip, Max: 30, Window: 15 * time.Minute}
}
func SignupIP(ip string) Limit { return Limit{Key: "signup:ip:" + ip, Max: 5, Window: time.Hour} }
func MailTarget(email string) Limit {
	return Limit{Key: "mail:target:" + email, Max: 3, Window: time.Hour}
}
func MailIP(ip string) Limit { return Limit{Key: "mail:ip:" + ip, Max: 10, Window: time.Hour} }

// MailDaily is every mail the app sends in the UTC day of now. scope (TYPLE_MAIL_CAP_SCOPE) keeps the tests' apart.
func MailDaily(scope string, now time.Time) Limit {
	if scope != "" {
		scope += ":"
	}
	return Limit{Key: "mail:global:" + scope + now.UTC().Format("2006-01-02"), Max: 80, Window: 24 * time.Hour}
}

// WeeklyDaily is MailDaily as the weekly reports count on it, leaving 30 for confirming and resetting.
func WeeklyDaily(scope string, now time.Time) Limit {
	limit := MailDaily(scope, now)
	limit.Reserve = 30
	return limit
}

// LimitIP is clientIp of limits.ts: the client of a request as the limits per address know it, read from its
// X-Forwarded-For (its last value; "unknown" without one). An IPv6 client is known by its /64. It is not ClientIP,
// Better Auth's reading of the same header.
func LimitIP(forwardedFor string) string {
	last := ""
	for _, value := range strings.Split(forwardedFor, ",") {
		if value = trimJS(value); value != "" {
			last = value
		}
	}
	if last == "" {
		return "unknown"
	}
	addr, err := netip.ParseAddr(last)
	if err != nil || addr.Is4() {
		return last
	}
	if addr.Is4In6() {
		return addr.Unmap().String()
	}
	b := addr.As16()
	groups := make([]string, 4)
	for i := range groups {
		groups[i] = strconv.FormatUint(uint64(b[2*i])<<8|uint64(b[2*i+1]), 16)
	}
	return strings.Join(groups, ":") + "::/64"
}

const tokenHeader = `{"alg":"HS256"}`

func tokenMAC(signed, secret string) []byte {
	h := hmac.New(sha256.New, []byte(secret))
	h.Write([]byte(signed))
	return h.Sum(nil)
}

// ConfirmToken is createEmailVerificationToken: the JWT of the link that confirms email for the account userID.
func ConfirmToken(secret, email, userID string, now time.Time) string {
	text := func(s string) string {
		var b strings.Builder
		encoder := json.NewEncoder(&b)
		encoder.SetEscapeHTML(false)
		_ = encoder.Encode(s)
		return strings.TrimSuffix(b.String(), "\n")
	}
	issued := now.Unix()
	payload := `{"email":` + text(email) + `,"userId":` + text(userID) + `,"iat":` + strconv.FormatInt(issued, 10) +
		`,"exp":` + strconv.FormatInt(issued+int64(ConfirmLifetime/time.Second), 10) + `}`
	encoding := base64.RawURLEncoding
	signed := encoding.EncodeToString([]byte(tokenHeader)) + "." + encoding.EncodeToString([]byte(payload))
	return signed + "." + encoding.EncodeToString(tokenMAC(signed, secret))
}

// ReadConfirmToken is verifyJWT and confirmEmail's reading of its claims: the address and account of a token signed under
// secret that has not ended at now. A token to change an address (updateTo) is none.
func ReadConfirmToken(token, secret string, now time.Time) (email, userID string, ok bool) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 || secret == "" {
		return "", "", false
	}
	encoding := base64.RawURLEncoding
	signature, err := encoding.DecodeString(parts[2])
	if err != nil || !hmac.Equal(signature, tokenMAC(parts[0]+"."+parts[1], secret)) {
		return "", "", false
	}
	header, headerErr := encoding.DecodeString(parts[0])
	payload, payloadErr := encoding.DecodeString(parts[1])
	var head, claims map[string]any
	if headerErr != nil || payloadErr != nil || json.Unmarshal(header, &head) != nil || json.Unmarshal(payload, &claims) != nil || head["alg"] != "HS256" {
		return "", "", false
	}
	// jose holds a token to its times only when it has them.
	seconds := math.Floor(float64(now.UnixMilli()) / 1000)
	if value, given := claims["exp"]; given {
		if ends, isNumber := value.(float64); !isNumber || ends <= seconds {
			return "", "", false
		}
	}
	if value, given := claims["nbf"]; given {
		if starts, isNumber := value.(float64); !isNumber || starts > seconds {
			return "", "", false
		}
	}
	email, hasEmail := claims["email"].(string)
	userID, hasUser := claims["userId"].(string)
	_, changes := claims["updateTo"]
	return email, userID, hasEmail && hasUser && !changes
}
