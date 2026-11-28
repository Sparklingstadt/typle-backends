package web

import (
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
)

func TestLocalLoginAllowed(t *testing.T) {
	cases := []struct {
		name string
		env  map[string]string
		base string
		want bool
	}{
		{"127", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1"}, "http://127.0.0.1:3101", true},
		{"localhost", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1"}, "http://localhost", true},
		{"ipv6", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1"}, "http://[::1]:3000", true},
		{"https", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1"}, "https://127.0.0.1", false},
		{"vercel", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1", "VERCEL": "1"}, "http://127.0.0.1", false},
		{"lan without host", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1"}, "http://192.168.1.5", false},
		{"lan with host", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1", "LOCAL_DEVELOPMENT_LAN_HOST": "192.168.1.5"}, "http://192.168.1.5", true},
		{"public", map[string]string{"LOCAL_DEVELOPMENT_LOGIN": "1", "LOCAL_DEVELOPMENT_LAN_HOST": "8.8.8.8"}, "http://8.8.8.8", false},
		{"off", map[string]string{}, "http://127.0.0.1", false},
	}
	for _, c := range cases {
		base, _ := url.Parse(c.base)
		if got := LocalLoginAllowed(func(k string) string { return c.env[k] }, base); got != c.want {
			t.Errorf("%s: got %v, want %v", c.name, got, c.want)
		}
	}
}

func TestLoginFromEnvProviders(t *testing.T) {
	env := map[string]string{"AUTH_URL": "http://localhost:3000", "AUTH_GITHUB_ID": "id", "AUTH_GITHUB_SECRET": "s", "AUTH_SID_ISSUER": "https://sid", "AUTH_SID_ID": "x", "AUTH_SID_SECRET": "y", "CRON_SECRET": "c", "COOKIE_CACHE_SECONDS": "3"}
	l := LoginFromEnv(func(k string) string { return env[k] })
	if l.GitHub == nil || l.GitHub.ID != "id" || l.SID == nil || l.SID.Issuer != "https://sid" || l.CronSecret != "c" || l.CookieCacheSeconds != 3 {
		t.Fatalf("unexpected %+v", l)
	}
	delete(env, "AUTH_GITHUB_SECRET")
	delete(env, "AUTH_SID_SECRET")
	l = LoginFromEnv(func(k string) string { return env[k] })
	if l.GitHub != nil || l.SID != nil {
		t.Fatalf("providers should be off: %+v", l)
	}
}

func TestLoginFromEnvReadsNodeEnv(t *testing.T) {
	for _, value := range []string{"", "production", "development"} {
		if got := LoginFromEnv(func(k string) string { return map[string]string{"NODE_ENV": value}[k] }).NodeEnv; got != value {
			t.Errorf("NodeEnv = %q, want %q", got, value)
		}
	}
}

func TestUnknownAuthPathIsNotFound(t *testing.T) {
	h := New(Config{BaseURL: &url.URL{Scheme: "http", Host: "localhost:3000"}})
	for _, c := range [][2]string{{"GET", "/api/auth/list-sessions"}, {"POST", "/api/auth/sign-in/local"}, {"POST", "/api/auth/callback/github"}} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(c[0], c[1], nil))
		if w.Code != http.StatusNotFound || w.Body.String() != "{\"error\":\"notFound\"}\n" {
			t.Errorf("%v: %d %q", c, w.Code, w.Body.String())
		}
		checkSecurityHeaders(t, c[1], w.Header())
	}
	for path, allow := range map[string]string{"/api/account/signout-everywhere": "POST", "/api/demo/reset": "GET"} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest("PATCH", path, nil))
		if w.Code != http.StatusMethodNotAllowed || w.Header().Get("Allow") != allow {
			t.Errorf("%s: %d Allow=%q", path, w.Code, w.Header().Get("Allow"))
		}
	}
}
