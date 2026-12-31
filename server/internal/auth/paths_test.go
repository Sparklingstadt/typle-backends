package auth

import "testing"

func TestPathAllowed(t *testing.T) {
	cases := []struct {
		method, path string
		local, demo  bool
		want         bool
	}{
		{"GET", "/api/auth/get-session", false, false, true},
		{"POST", "/api/auth/get-session", false, false, false},
		{"POST", "/api/auth/sign-out", false, false, true},
		{"POST", "/api/auth/sign-in/social", false, false, true},
		{"GET", "/api/auth/callback/github", false, false, true},
		{"GET", "/api/auth/callback/sid", false, false, false},
		{"GET", "/api/auth/callback/ffpf", false, false, false},
		{"POST", "/api/auth/sign-in/local", false, false, false},
		{"POST", "/api/auth/sign-in/local", true, false, true},
		{"POST", "/api/auth/sign-in/demo", false, true, true},
		{"POST", "/api/auth/sign-in/email", true, true, false},
		{"GET", "/api/auth/session", false, false, false},
		{"GET", "/api/auth", false, false, false},
	}
	for _, c := range cases {
		if got := PathAllowed(c.method, c.path, c.local, c.demo, false); got != c.want {
			t.Errorf("PathAllowed(%s %s, %v, %v) = %v, want %v", c.method, c.path, c.local, c.demo, got, c.want)
		}
	}
}

func TestEmailLoginPathsAreAllowedOnlyWhileItIsOn(t *testing.T) {
	for _, path := range []string{"/sign-up/email", "/sign-in/email", "/send-verification-email", "/confirm-email", "/request-password-reset", "/reset-password", "/change-password"} {
		if !PathAllowed("POST", "/api/auth"+path, false, false, true) || PathAllowed("POST", "/api/auth"+path, true, true, false) || PathAllowed("GET", "/api/auth"+path, true, true, true) {
			t.Errorf("%s is not allowed as it should be", path)
		}
	}
	// Better Auth's own confirmation and reset links are never answered.
	for _, path := range []string{"/verify-email", "/reset-password/token", "/set-password", "/verify-password"} {
		if PathAllowed("GET", "/api/auth"+path, true, true, true) || PathAllowed("POST", "/api/auth"+path, true, true, true) {
			t.Errorf("%s is allowed", path)
		}
	}
}

func TestCookieCacheSeconds(t *testing.T) {
	cases := map[string]int{"": 300, "3": 3, "300": 300, "301": 300, "0": 300, "1.5": 300, "-1": 300, " 3": 300, "007": 7, "99999999999999999999": 300}
	for in, want := range cases {
		if got := CookieCacheSeconds(in); got != want {
			t.Errorf("CookieCacheSeconds(%q) = %d, want %d", in, got, want)
		}
	}
}
