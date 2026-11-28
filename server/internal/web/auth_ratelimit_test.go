package web

import (
	"net/http"
	"testing"
	"time"
)

func limitedHarness(t *testing.T, store Store, nodeEnv string) *harness {
	t.Helper()
	return loginHarness(t, store, func(c *Config) { c.NodeEnv = nodeEnv })
}

func forwarded(ip string) func(*http.Request) {
	return func(r *http.Request) { r.Header.Set("X-Forwarded-For", ip) }
}

// Better Auth's limiter is on only in production, over every /api/auth path.
func TestRateLimitAnswers429InProduction(t *testing.T) {
	store := newUserStore()
	h := limitedHarness(t, store, "production")
	for i := 0; i < 3; i++ {
		if response := h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.1")); response.Code != http.StatusOK {
			t.Fatalf("request %d = %d", i, response.Code)
		}
	}
	response := h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.1"))
	if response.Code != http.StatusTooManyRequests ||
		response.Body.String() != `{"message":"Too many requests. Please try again later."}` ||
		response.Header().Get("Content-Type") != "application/json" || response.Header().Get("X-Retry-After") != "10" {
		t.Fatalf("response = %d %q %v", response.Code, response.Body, response.Header())
	}
	if response.Header().Get("X-Frame-Options") == "" {
		t.Fatal("the 429 lacks the security headers")
	}
	if len(store.made) != 3 {
		t.Fatalf("made %d sessions", len(store.made))
	}
	// Another address has its own count, and so has another path.
	if got := h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.2")); got.Code != http.StatusOK {
		t.Fatalf("another address = %d", got.Code)
	}
	if got := h.authRequest(http.MethodGet, "get-session", nil, forwarded("203.0.113.1")); got.Code != http.StatusOK {
		t.Fatalf("get-session = %d", got.Code)
	}
}

// The limiter runs before the path is judged: a path that is refused with 404 is counted too.
func TestRateLimitCountsEveryAuthPath(t *testing.T) {
	h := limitedHarness(t, newUserStore(), "production")
	for i := 0; i < 100; i++ {
		if response := h.authRequest(http.MethodGet, "unknown", nil, forwarded("203.0.113.1")); response.Code != http.StatusNotFound {
			t.Fatalf("request %d = %d", i, response.Code)
		}
	}
	if response := h.authRequest(http.MethodGet, "unknown/", nil, forwarded("203.0.113.1")); response.Code != http.StatusTooManyRequests {
		t.Fatalf("101st = %d", response.Code)
	}
}

// A chain of addresses, or none, cannot be told apart: they share one bucket per path.
func TestRateLimitSharesABucketWithoutOneAddress(t *testing.T) {
	h := limitedHarness(t, newUserStore(), "production")
	for i := 0; i < 3; i++ {
		h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.1, 10.0.0.1"))
	}
	if response := h.authRequest(http.MethodPost, "sign-in/local", nil); response.Code != http.StatusTooManyRequests {
		t.Fatalf("no address = %d", response.Code)
	}
}

func TestRateLimitEndsWithItsWindow(t *testing.T) {
	clock := authNow
	h := loginHarness(t, newUserStore(), func(c *Config) {
		c.NodeEnv = "production"
		c.Now = func() time.Time { return clock }
	})
	for i := 0; i < 3; i++ {
		h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.1"))
	}
	if response := h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.1")); response.Code != http.StatusTooManyRequests {
		t.Fatalf("4th = %d", response.Code)
	}
	clock = clock.Add(10 * time.Second)
	if response := h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.1")); response.Code != http.StatusOK {
		t.Fatalf("after the window = %d", response.Code)
	}
}

func TestRateLimitIsOffOutsideProduction(t *testing.T) {
	for _, env := range []string{"", "development", "test"} {
		h := limitedHarness(t, newUserStore(), env)
		for i := 0; i < 10; i++ {
			if response := h.authRequest(http.MethodPost, "sign-in/local", nil, forwarded("203.0.113.1")); response.Code != http.StatusOK {
				t.Fatalf("NODE_ENV=%q request %d = %d", env, i, response.Code)
			}
		}
	}
}
