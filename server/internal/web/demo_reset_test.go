package web

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
)

const demoReset = "/api/demo/reset"

func resetRequest(h *harness, authorization string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(http.MethodGet, demoReset, nil)
	if authorization != "" {
		r.Header.Set("Authorization", authorization)
	}
	response := httptest.NewRecorder()
	h.handler.ServeHTTP(response, r)
	return response
}

func TestDemoResetRefusals(t *testing.T) {
	on := func(c *Config) { c.CronSecret, c.DemoLogin = "cron-secret", true }
	h := newHarness(t, &fakeWorkspaces{}, testBase, on)
	for _, authorization := range map[string]string{
		"none": "", "wrong": "Bearer wrong", "no scheme": "cron-secret", "a prefix": "Bearer cron-secre", "longer": "Bearer cron-secret2",
	} {
		expectError(t, resetRequest(h, authorization), http.StatusUnauthorized, "loginRequired")
	}
	// A blank secret matches nothing, not even a blank Bearer.
	blank := newHarness(t, &fakeWorkspaces{}, testBase, func(c *Config) { c.DemoLogin = true })
	for _, authorization := range []string{"", "Bearer ", "Bearer"} {
		expectError(t, resetRequest(blank, authorization), http.StatusUnauthorized, "loginRequired")
	}
	// Without DEMO_LOGIN the right secret finds nothing.
	off := newHarness(t, &fakeWorkspaces{}, testBase, func(c *Config) { c.CronSecret = "cron-secret" })
	expectError(t, resetRequest(off, "Bearer cron-secret"), http.StatusNotFound, "notFound")
	// Only GET.
	post := httptest.NewRecorder()
	h.handler.ServeHTTP(post, httptest.NewRequest(http.MethodPost, demoReset, nil))
	expectError(t, post, http.StatusMethodNotAllowed, "methodNotAllowed")
	if post.Header().Get("Allow") != "GET" {
		t.Fatalf("Allow = %q", post.Header().Get("Allow"))
	}
}

func TestDemoResetWhenTheDatabaseFails(t *testing.T) {
	fails := &fakeWorkspaces{}
	fails.err = context.DeadlineExceeded
	h := newHarness(t, fails, testBase, func(c *Config) { c.CronSecret, c.DemoLogin = "cron-secret", true })
	expectError(t, resetRequest(h, "Bearer cron-secret"), http.StatusServiceUnavailable, "databaseUnavailable")
	if len(h.reports) != 1 || h.reports[0] != "demo.reset" {
		t.Fatalf("reports = %v", h.reports)
	}
}

// A visitor's save that comes between the read and the write is a conflict, tried again up to 3 times.
func TestDemoResetTriesAgainOnAConflict(t *testing.T) {
	for conflicts, want := range map[int]int{0: http.StatusOK, 2: http.StatusOK, 3: http.StatusServiceUnavailable} {
		racing := &conflicting{left: conflicts}
		racing.saved = &store.Saved{Revision: 4}
		h := newHarness(t, racing, testBase, func(c *Config) { c.CronSecret, c.DemoLogin = "cron-secret", true })
		if response := resetRequest(h, "Bearer cron-secret"); response.Code != want {
			t.Errorf("%d conflicts: %d %s; want %d", conflicts, response.Code, response.Body, want)
		}
	}
}

type conflicting struct {
	fakeWorkspaces
	left int
}

func (c *conflicting) WriteRevision(ctx context.Context, owner string, revision int, change store.Change) (*store.Saved, error) {
	if c.left > 0 {
		c.left--
		return nil, store.ErrConflict
	}
	return c.fakeWorkspaces.WriteRevision(ctx, owner, revision, change)
}

func TestDemoReset(t *testing.T) {
	s, _ := realStore(t)
	ctx := t.Context()
	conn, err := pgx.Connect(ctx, testDatabase(t))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close(ctx)
	// The shared demo account's user, whose sessions and workspace the reset touches: the row the demo login makes
	// (auth.DemoUser's name and made-up email), so that a later E2E demo login in the same database finds what it
	// would have made.
	if _, err := conn.Exec(ctx, `INSERT INTO typle_auth_users (id, name, email, email_verified, image) VALUES ($1, $2, $3, true, '')
		ON CONFLICT (id) DO NOTHING`, auth.DemoUser.ID, auth.DemoUser.Name, auth.AccountEmail(auth.DemoUser.ID)); err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	live, err := s.CreateSession(ctx, "demo:shared", now.Add(time.Hour), "", "")
	if err != nil {
		t.Fatal(err)
	}
	ended, err := s.CreateSession(ctx, "demo:shared", now.Add(-time.Hour), "", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		_, _ = conn.Exec(ctx, `DELETE FROM typle_auth_sessions WHERE token = ANY($1)`, []string{live.Token, ended.Token})
	})
	before := 0
	if saved, err := s.ReadRevision(ctx, "demo:shared"); err != nil {
		t.Fatal(err)
	} else if saved != nil {
		before = saved.Revision
	}

	h := newHarness(t, s, testBase, func(c *Config) { c.CronSecret, c.DemoLogin = "cron-secret", true })
	response := resetRequest(h, "Bearer cron-secret")
	if response.Code != http.StatusOK || response.Body.String() != `{"revision":`+strconv.Itoa(before+1)+"}\n" {
		t.Fatalf("response = %d %q; want revision %d", response.Code, response.Body, before+1)
	}
	expectPrivate(t, response)
	if _, _, found, _ := s.FindSession(ctx, ended.Token); found {
		t.Fatal("the ended demo session is still there")
	}
	if _, _, found, _ := s.FindSession(ctx, live.Token); !found {
		t.Fatal("the live demo session was deleted")
	}
	saved, err := s.ReadRevision(ctx, "demo:shared")
	if err != nil || saved == nil || saved.Revision != before+1 {
		t.Fatalf("saved = %+v, %v", saved, err)
	}
	// Reset again: the revision goes up, never back.
	if response := resetRequest(h, "Bearer cron-secret"); response.Body.String() != `{"revision":`+strconv.Itoa(before+2)+"}\n" {
		t.Fatalf("second reset = %q", response.Body)
	}
}
