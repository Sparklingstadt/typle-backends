package session

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// The session_data cookie: Better Auth's cookie cache (session.cookieCache in src/server/betterAuth.ts), with which
// auth.api.getSession answers without the session row while the cookie lasts. typle-r uses the "compact" strategy
// (setCookieCache and decodeCookieCache of better-auth/dist/cookies/index.mjs, Better Auth 1.7.28):
//
//	base64url(JSON.stringify({ session: <payload>, expiresAt: <ms>, signature }))       without padding
//	<payload>  = { session: <session row>, user: <user row>, updatedAt: <ms>, version: "1" }
//	signature  = base64url(HMAC-SHA256(secret, JSON.stringify({ ...<payload>, expiresAt })))  without padding
//
// The rows are written as Better Auth's adapter gives them (transformOutput walks the table's fields in order, id last)
// with their dates as toISOString writes them. A value over 4 KB would be split into session_data.0, .1, ...
// (session-store.mjs); typle-r's rows are far smaller, so the value is written whole, and a split one is not read (the
// session row is read instead).

// SessionRow is a typle_auth_sessions row as the cookie cache holds it.
type SessionRow struct {
	ID, Token, UserID               string
	ExpiresAt, CreatedAt, UpdatedAt time.Time
	IPAddress, UserAgent            *string
}

// UserRow is a typle_auth_users row as the cookie cache holds it (parseUserOutput: every field of the user table).
type UserRow struct {
	ID, Name, Email      string
	EmailVerified        bool
	Image                *string
	CreatedAt, UpdatedAt time.Time
}

// CachePayload is what a session_data cookie holds: the session, its user, when it was written (ms since the epoch)
// and the cache's version ("1", Better Auth's default).
type CachePayload struct {
	Session   SessionRow
	User      UserRow
	UpdatedAt int64
	Version   string
}

// errNotJSON is a row that JSON.stringify could write but Go cannot match byte for byte.
var errNotJSON = errors.New("session: the cookie cache cannot hold this row")

// EncodeCache is the session_data value setCookieCache writes for p at now, lasting maxAge (60 s when it is not
// positive, as `options.maxAge || 60`). An empty Version is "1", and a zero UpdatedAt is now.
func EncodeCache(p CachePayload, secret string, maxAge time.Duration, now time.Time) (string, error) {
	if p.Version == "" {
		p.Version = "1"
	}
	if p.UpdatedAt == 0 {
		p.UpdatedAt = now.UnixMilli()
	}
	if maxAge <= 0 {
		maxAge = 60 * time.Second
	}
	expiresAt := now.UnixMilli() + maxAge.Milliseconds()

	var b jsWriter
	b.raw("{")
	b.rows(p)
	b.raw(`,"updatedAt":`)
	b.raw(strconv.FormatInt(p.UpdatedAt, 10))
	b.raw(`,"version":`)
	b.str(p.Version)
	b.raw(`}`)
	if b.err != nil {
		return "", b.err
	}
	payload := b.String()
	outer := `{"session":` + payload + `,"expiresAt":` + strconv.FormatInt(expiresAt, 10) +
		`,"signature":"` + cacheSignature(secret, payload, expiresAt) + `"}`
	return base64.RawURLEncoding.EncodeToString([]byte(outer)), nil
}

// Output is the JSON that get-session answers with for p's session and user: {"session":<row>,"user":<row>}, the rows as
// the cookie cache holds them (parseSessionOutput and parseUserOutput keep every field).
func Output(p CachePayload) (string, error) {
	var b jsWriter
	b.raw("{")
	b.rows(p)
	b.raw("}")
	if b.err != nil {
		return "", b.err
	}
	return b.String(), nil
}

// UserOutput is the JSON of a user row alone, as an answer of Better Auth has it (parseUserOutput).
func UserOutput(user UserRow) (string, error) {
	out, err := Output(CachePayload{User: user})
	_, row, _ := strings.Cut(out, `,"user":`)
	return strings.TrimSuffix(row, "}"), err
}

// rows writes "session":{...},"user":{...}, each row's fields in the order the adapter gives them.
func (b *jsWriter) rows(p CachePayload) {
	b.raw(`"session":{"expiresAt":`)
	b.date(p.Session.ExpiresAt)
	b.raw(`,"token":`)
	b.str(p.Session.Token)
	b.raw(`,"createdAt":`)
	b.date(p.Session.CreatedAt)
	b.raw(`,"updatedAt":`)
	b.date(p.Session.UpdatedAt)
	b.raw(`,"ipAddress":`)
	b.nullable(p.Session.IPAddress)
	b.raw(`,"userAgent":`)
	b.nullable(p.Session.UserAgent)
	b.raw(`,"userId":`)
	b.str(p.Session.UserID)
	b.raw(`,"id":`)
	b.str(p.Session.ID)
	b.raw(`},"user":{"name":`)
	b.str(p.User.Name)
	b.raw(`,"email":`)
	b.str(p.User.Email)
	b.raw(`,"emailVerified":`)
	b.raw(strconv.FormatBool(p.User.EmailVerified))
	b.raw(`,"image":`)
	b.nullable(p.User.Image)
	b.raw(`,"createdAt":`)
	b.date(p.User.CreatedAt)
	b.raw(`,"updatedAt":`)
	b.date(p.User.UpdatedAt)
	b.raw(`,"id":`)
	b.str(p.User.ID)
	b.raw(`}`)
}

// cacheSignature is the HMAC of JSON.stringify({ ...payload, expiresAt }) under secret in base64url without padding.
// payload is the JSON of an object as JSON.stringify wrote it (which JSON.parse and JSON.stringify give back as it is):
// spreading it and adding expiresAt writes the same object with ,"expiresAt":<ms> before its closing brace.
func cacheSignature(secret, payload string, expiresAt int64) string {
	field := `"expiresAt":` + strconv.FormatInt(expiresAt, 10) + "}"
	var signed string
	if payload == "{}" {
		signed = "{" + field
	} else {
		signed = strings.TrimSuffix(payload, "}") + "," + field
	}
	h := hmac.New(sha256.New, []byte(secret))
	h.Write([]byte(signed))
	return base64.RawURLEncoding.EncodeToString(h.Sum(nil))
}

// maxSafeInteger is Number.MAX_SAFE_INTEGER: a larger expiresAt is not written back by JSON.stringify as it was sent.
const maxSafeInteger = 1<<53 - 1

// DecodeCache reads a session_data value as getSession uses it: decodeCookieCache (base64url, the compact JSON, its
// signature under secret and the payload's shape), then the cache's end and the session's end, each over once before
// now (expiresAt < now). The value is URL-decoded first as better-call's getCookie decodes it. Whether the cache is of
// the session the session_token cookie names is the caller's to check. ok is false for any value Better Auth would not
// answer from, and for an empty secret.
func DecodeCache(value, secret string, now time.Time) (p CachePayload, ok bool) {
	if secret == "" || value == "" {
		return CachePayload{}, false
	}
	if decoded, err := url.PathUnescape(value); err == nil {
		value = decoded
	}
	data, ok := decodeBase64(value)
	if !ok || !utf8.Valid(data) {
		return CachePayload{}, false
	}
	// parseCompactCookieCache: session an object, expiresAt a number, signature a string. Keys are read exactly
	// (encoding/json would match "Session" too), the last of a repeated key winning as in JSON.parse.
	outer, ok := object(data)
	if !ok {
		return CachePayload{}, false
	}
	payload := outer["session"]
	var signature string
	expiresAt, isInt := integer(outer["expiresAt"])
	if !bytes.HasPrefix(payload, []byte("{")) || !isInt || json.Unmarshal(outer["signature"], &signature) != nil ||
		!strings.HasPrefix(string(outer["signature"]), `"`) {
		return CachePayload{}, false
	}
	sent, ok := decodeBase64(signature)
	if !ok {
		return CachePayload{}, false
	}
	want, _ := base64.RawURLEncoding.DecodeString(cacheSignature(secret, string(payload), expiresAt))
	if !hmac.Equal(sent, want) {
		return CachePayload{}, false
	}
	p, ok = parsePayload(payload)
	if !ok {
		return CachePayload{}, false
	}
	// getSession: a cache of another version, or one whose own end or whose session's end has passed, is not used.
	ms := now.UnixMilli()
	if p.Version != "1" || expiresAt < ms || p.Session.ExpiresAt.UnixMilli() < ms {
		return CachePayload{}, false
	}
	return p, true
}

// decodeBase64 decodes as base64Url.decode of @better-auth/utils: up to the first "=", in the URL alphabet when the text
// has a "-" or "_" and in the standard one otherwise.
func decodeBase64(s string) ([]byte, bool) {
	if at := strings.IndexByte(s, '='); at >= 0 {
		s = s[:at]
	}
	encoding := base64.RawStdEncoding
	if strings.ContainsAny(s, "-_") {
		encoding = base64.RawURLEncoding
	}
	data, err := encoding.DecodeString(s)
	return data, err == nil
}

// object is a JSON object's fields by exact key.
func object(data []byte) (map[string]json.RawMessage, bool) {
	if !bytes.HasPrefix(bytes.TrimLeft(data, " \t\r\n"), []byte("{")) {
		return nil, false
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(data, &fields); err != nil || fields == nil {
		return nil, false
	}
	return fields, true
}

// integer is a JSON number that is a safe integer, written as JSON.stringify writes it back.
func integer(raw json.RawMessage) (int64, bool) {
	n, err := strconv.ParseInt(string(raw), 10, 64)
	if err != nil || n > maxSafeInteger || n < -maxSafeInteger || strconv.FormatInt(n, 10) != string(raw) {
		return 0, false
	}
	return n, true
}

// parsePayload checks the payload as parseCookieCachePayload does (cookies/cache.mjs, with the session and user
// schemas of @better-auth/core/db): the session's id, userId, token and expiresAt, its user's id, email and name, the
// updatedAt number and an optional version, each of its type; dates are ISO strings (revived by safeJSONParse); other
// fields are allowed.
func parsePayload(data []byte) (CachePayload, bool) {
	fields, ok := object(data)
	if !ok {
		return CachePayload{}, false
	}
	var p CachePayload
	var updatedAt float64
	if json.Unmarshal(fields["updatedAt"], &updatedAt) != nil || !isNumber(fields["updatedAt"]) {
		return CachePayload{}, false
	}
	p.UpdatedAt = int64(updatedAt)
	p.Version = "1"
	if raw, present := fields["version"]; present {
		if !stringField(raw, &p.Version) {
			return CachePayload{}, false
		}
		if p.Version == "" {
			p.Version = "1" // session.version || "1"
		}
	}

	s, ok := object(fields["session"])
	if !ok {
		return CachePayload{}, false
	}
	if !stringField(s["id"], &p.Session.ID) || !stringField(s["userId"], &p.Session.UserID) ||
		!stringField(s["token"], &p.Session.Token) || !dateField(s["expiresAt"], &p.Session.ExpiresAt) ||
		!optionalDate(s, "createdAt", &p.Session.CreatedAt) || !optionalDate(s, "updatedAt", &p.Session.UpdatedAt) ||
		!nullableField(s, "ipAddress", &p.Session.IPAddress) || !nullableField(s, "userAgent", &p.Session.UserAgent) {
		return CachePayload{}, false
	}

	u, ok := object(fields["user"])
	if !ok {
		return CachePayload{}, false
	}
	if !stringField(u["id"], &p.User.ID) || !stringField(u["email"], &p.User.Email) || !stringField(u["name"], &p.User.Name) ||
		!nullableField(u, "image", &p.User.Image) ||
		!optionalDate(u, "createdAt", &p.User.CreatedAt) || !optionalDate(u, "updatedAt", &p.User.UpdatedAt) {
		return CachePayload{}, false
	}
	if raw, present := u["emailVerified"]; present {
		if string(raw) != "true" && string(raw) != "false" {
			return CachePayload{}, false
		}
		p.User.EmailVerified = string(raw) == "true"
	}
	return p, true
}

func isNumber(raw json.RawMessage) bool {
	return len(raw) > 0 && (raw[0] == '-' || '0' <= raw[0] && raw[0] <= '9')
}

func stringField(raw json.RawMessage, to *string) bool {
	return len(raw) > 0 && raw[0] == '"' && json.Unmarshal(raw, to) == nil
}

// nullableField is a string that may be null or left out (z.string().nullish()).
func nullableField(fields map[string]json.RawMessage, key string, to **string) bool {
	raw, present := fields[key]
	if !present || string(raw) == "null" {
		*to = nil
		return true
	}
	var s string
	if !stringField(raw, &s) {
		return false
	}
	*to = &s
	return true
}

// isoDate is iso8601Regex of @better-auth/core/utils/json: the strings safeJSONParse revives as dates.
var isoDate = regexp.MustCompile(`^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$`)

func dateField(raw json.RawMessage, to *time.Time) bool {
	var s string
	if !stringField(raw, &s) || !isoDate.MatchString(s) {
		return false
	}
	parsed, err := time.Parse(time.RFC3339Nano, s)
	if err != nil {
		return false
	}
	*to = parsed.Truncate(time.Millisecond)
	return true
}

// optionalDate is a date that may be left out (z.date().default(...)); the zero time then.
func optionalDate(fields map[string]json.RawMessage, key string, to *time.Time) bool {
	raw, present := fields[key]
	return !present || dateField(raw, to)
}

// jsWriter writes JSON as JavaScript's JSON.stringify does, which encoding/json does not quite (it escapes <, >, &,
// U+2028 and U+2029).
type jsWriter struct {
	strings.Builder
	err error
}

func (w *jsWriter) raw(s string) { w.WriteString(s) }

func (w *jsWriter) str(s string) {
	if !utf8.ValidString(s) {
		w.err = errNotJSON
		return
	}
	const hex = "0123456789abcdef"
	w.WriteByte('"')
	for i := 0; i < len(s); i++ {
		switch c := s[i]; c {
		case '"':
			w.WriteString(`\"`)
		case '\\':
			w.WriteString(`\\`)
		case '\b':
			w.WriteString(`\b`)
		case '\f':
			w.WriteString(`\f`)
		case '\n':
			w.WriteString(`\n`)
		case '\r':
			w.WriteString(`\r`)
		case '\t':
			w.WriteString(`\t`)
		default:
			if c < 0x20 {
				w.WriteString(`\u00`)
				w.WriteByte(hex[c>>4])
				w.WriteByte(hex[c&15])
			} else {
				w.WriteByte(c)
			}
		}
	}
	w.WriteByte('"')
}

func (w *jsWriter) nullable(s *string) {
	if s == nil {
		w.raw("null")
		return
	}
	w.str(*s)
}

// date writes t as Date's toISOString does: UTC to the millisecond. toISOString writes the years past 9999 otherwise
// (+012345), which no session reaches; they are refused.
func (w *jsWriter) date(t time.Time) {
	t = t.UTC()
	if t.Year() < 0 || t.Year() > 9999 {
		w.err = errNotJSON
		return
	}
	w.raw(`"` + t.Format("2006-01-02T15:04:05.000Z") + `"`)
}
