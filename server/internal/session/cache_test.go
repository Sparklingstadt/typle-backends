package session

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"
)

// cacheFixture is testdata/compact-cache.json, written by scripts/make-cache-fixture.cjs: a session_data value that
// Better Auth's setCookieCache made, and what it was made from.
type cacheFixture struct {
	Secret  string `json:"secret"`
	Now     int64  `json:"now"`
	MaxAge  int    `json:"maxAge"`
	Session struct {
		ExpiresAt, Token, CreatedAt, UpdatedAt string
		IPAddress, UserAgent                   *string
		UserID                                 string `json:"userId"`
		ID                                     string `json:"id"`
	} `json:"session"`
	User struct {
		Name, Email          string
		EmailVerified        bool
		Image                *string
		CreatedAt, UpdatedAt string
		ID                   string `json:"id"`
	} `json:"user"`
	Cookie struct {
		Name  string `json:"name"`
		Value string `json:"value"`
	} `json:"cookie"`
}

func loadCacheFixture(t *testing.T) cacheFixture {
	t.Helper()
	data, err := os.ReadFile("testdata/compact-cache.json")
	if err != nil {
		t.Fatal(err)
	}
	var f cacheFixture
	if err := json.Unmarshal(data, &f); err != nil {
		t.Fatal(err)
	}
	return f
}

func isoTime(t *testing.T, value string) time.Time {
	t.Helper()
	parsed, err := time.Parse(time.RFC3339Nano, value)
	if err != nil {
		t.Fatal(err)
	}
	return parsed
}

// payload is the fixture's input as a CachePayload, with the updatedAt Better Auth gave it (Date.now).
func (f cacheFixture) payload(t *testing.T) CachePayload {
	return CachePayload{
		Session: SessionRow{
			ID: f.Session.ID, Token: f.Session.Token, UserID: f.Session.UserID,
			ExpiresAt: isoTime(t, f.Session.ExpiresAt), CreatedAt: isoTime(t, f.Session.CreatedAt), UpdatedAt: isoTime(t, f.Session.UpdatedAt),
			IPAddress: f.Session.IPAddress, UserAgent: f.Session.UserAgent,
		},
		User: UserRow{
			ID: f.User.ID, Name: f.User.Name, Email: f.User.Email, EmailVerified: f.User.EmailVerified, Image: f.User.Image,
			CreatedAt: isoTime(t, f.User.CreatedAt), UpdatedAt: isoTime(t, f.User.UpdatedAt),
		},
		UpdatedAt: f.Now,
		Version:   "1",
	}
}

func (f cacheFixture) now() time.Time { return time.UnixMilli(f.Now) }

func TestDecodeCacheReadsBetterAuthsValue(t *testing.T) {
	f := loadCacheFixture(t)
	got, ok := DecodeCache(f.Cookie.Value, f.Secret, f.now())
	if !ok {
		t.Fatal("Better Auth's value did not open")
	}
	if got.Session.Token != f.Session.Token || got.User.ID != f.User.ID {
		t.Fatalf("token %q, user %q", got.Session.Token, got.User.ID)
	}
	if !equalPayloads(got, f.payload(t)) {
		t.Fatalf("payload = %+v\nwant %+v", got, f.payload(t))
	}
	// Up to its last millisecond, and not after (getSession: expiresAt < now is over).
	end := f.now().Add(time.Duration(f.MaxAge) * time.Second)
	if _, ok := DecodeCache(f.Cookie.Value, f.Secret, end); !ok {
		t.Error("refused at its last millisecond")
	}
	if _, ok := DecodeCache(f.Cookie.Value, f.Secret, end.Add(time.Millisecond)); ok {
		t.Error("opened after its end")
	}
}

func TestEncodeCacheRoundTrips(t *testing.T) {
	f := loadCacheFixture(t)
	p := f.payload(t)
	value, err := EncodeCache(p, f.Secret, time.Duration(f.MaxAge)*time.Second, f.now())
	if err != nil {
		t.Fatal(err)
	}
	got, ok := DecodeCache(value, f.Secret, f.now())
	if !ok || !equalPayloads(got, p) {
		t.Fatalf("round trip = %+v, %v", got, ok)
	}
	// Made from the same rows at the same time, the value is Better Auth's own, byte for byte.
	if value != f.Cookie.Value {
		t.Errorf("EncodeCache = %s\nBetter Auth = %s", value, f.Cookie.Value)
	}
	// And its signature checks out as decodeCookieCache checks it: over JSON.stringify({...session, expiresAt}).
	var outer struct {
		Session   json.RawMessage `json:"session"`
		ExpiresAt int64           `json:"expiresAt"`
		Signature string          `json:"signature"`
	}
	decoded, err := base64.RawURLEncoding.DecodeString(value)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(decoded, &outer); err != nil {
		t.Fatal(err)
	}
	signed := strings.TrimSuffix(string(outer.Session), "}") + `,"expiresAt":` + strconv.FormatInt(outer.ExpiresAt, 10) + "}"
	h := hmac.New(sha256.New, []byte(f.Secret))
	h.Write([]byte(signed))
	if want := base64.RawURLEncoding.EncodeToString(h.Sum(nil)); outer.Signature != want {
		t.Errorf("signature %s, want %s", outer.Signature, want)
	}
	if outer.ExpiresAt != f.Now+int64(f.MaxAge)*1000 {
		t.Errorf("expiresAt = %d", outer.ExpiresAt)
	}
}

func TestDecodeCacheRefuses(t *testing.T) {
	f := loadCacheFixture(t)
	now := f.now()
	good := f.Cookie.Value
	decoded, _ := base64.RawURLEncoding.DecodeString(good)
	reencode := func(s string) string { return base64.RawURLEncoding.EncodeToString([]byte(s)) }
	sig := strings.Index(string(decoded), `"signature":"`) + len(`"signature":"`)
	flipped := []byte(string(decoded))
	if flipped[sig] == 'A' {
		flipped[sig] = 'B'
	} else {
		flipped[sig] = 'A'
	}
	// A session that ended before now, signed properly.
	ended := f.payload(t)
	ended.Session.ExpiresAt = now.Add(-time.Millisecond)
	endedValue, err := EncodeCache(ended, f.Secret, 5*time.Minute, now)
	if err != nil {
		t.Fatal(err)
	}
	for name, c := range map[string]struct {
		value, secret string
		now           time.Time
	}{
		"signature changed": {reencode(string(flipped)), f.Secret, now},
		"other secret":      {good, "another secret", now},
		"empty secret":      {good, "", now},
		"cache ended":       {good, f.Secret, now.Add(time.Duration(f.MaxAge)*time.Second + time.Second)},
		"session ended":     {endedValue, f.Secret, now},
		"not base64":        {"!!!" + good, f.Secret, now},
		"not JSON":          {reencode("not json"), f.Secret, now},
		"empty":             {"", f.Secret, now},
		"no signature":      {reencode(strings.Replace(string(decoded), `"signature"`, `"signatur"`, 1)), f.Secret, now},
	} {
		if _, ok := DecodeCache(c.value, c.secret, c.now); ok {
			t.Errorf("%s: opened", name)
		}
	}
}

func TestCookies(t *testing.T) {
	token, data, dontRemember := Cookies(false, 3)
	if token.Name != "better-auth.session_token" || token.MaxAge == nil || *token.MaxAge != 2592000 {
		t.Errorf("token = %+v", token)
	}
	if data.Name != "better-auth.session_data" || data.MaxAge == nil || *data.MaxAge != 3 {
		t.Errorf("data = %+v", data)
	}
	if dontRemember.Name != "better-auth.dont_remember" || dontRemember.MaxAge != nil {
		t.Errorf("dont_remember = %+v", dontRemember)
	}
	for _, c := range []Cookie{token, data, dontRemember} {
		if c.Path != "/" || !c.HTTPOnly || c.SameSite != "Lax" || c.Secure {
			t.Errorf("%s = %+v", c.Name, c)
		}
	}
	if got := SetCookie(data, "abc"); got != "better-auth.session_data=abc; Max-Age=3; Path=/; HttpOnly; SameSite=Lax" {
		t.Errorf("SetCookie = %q", got)
	}
	if got := SetCookie(dontRemember, "v"); got != "better-auth.dont_remember=v; Path=/; HttpOnly; SameSite=Lax" {
		t.Errorf("SetCookie without Max-Age = %q", got)
	}
	if got := Expire(data); got != "better-auth.session_data=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax" {
		t.Errorf("Expire = %q", got)
	}

	token, data, dontRemember = Cookies(true, 300)
	if token.Name != "__Secure-better-auth.session_token" || data.Name != "__Secure-better-auth.session_data" ||
		dontRemember.Name != "__Secure-better-auth.dont_remember" || *data.MaxAge != 300 {
		t.Errorf("secure = %+v %+v %+v", token, data, dontRemember)
	}
	for _, c := range []Cookie{token, data, dontRemember} {
		if !c.Secure {
			t.Errorf("%s without Secure", c.Name)
		}
	}
	if got := Expire(token); got != "__Secure-better-auth.session_token=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax" {
		t.Errorf("Expire secure = %q", got)
	}
}

func equalPayloads(a, b CachePayload) bool {
	same := func(x, y *string) bool { return (x == nil) == (y == nil) && (x == nil || *x == *y) }
	return a.Session.ID == b.Session.ID && a.Session.Token == b.Session.Token && a.Session.UserID == b.Session.UserID &&
		a.Session.ExpiresAt.Equal(b.Session.ExpiresAt) && a.Session.CreatedAt.Equal(b.Session.CreatedAt) &&
		a.Session.UpdatedAt.Equal(b.Session.UpdatedAt) && same(a.Session.IPAddress, b.Session.IPAddress) &&
		same(a.Session.UserAgent, b.Session.UserAgent) &&
		a.User.ID == b.User.ID && a.User.Name == b.User.Name && a.User.Email == b.User.Email &&
		a.User.EmailVerified == b.User.EmailVerified && same(a.User.Image, b.User.Image) &&
		a.User.CreatedAt.Equal(b.User.CreatedAt) && a.User.UpdatedAt.Equal(b.User.UpdatedAt) &&
		a.UpdatedAt == b.UpdatedAt && a.Version == b.Version
}
