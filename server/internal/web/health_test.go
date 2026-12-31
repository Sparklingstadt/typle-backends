package web

import (
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
	"github.com/sparklingstadt/typle-backends/server/internal/workspace"
)

// fakeStore is a database whose every call returns err (nil: it answers, with nothing in it).
type fakeStore struct {
	// Not implemented: the tests of the email login and the weekly report have stores of their own.
	EmailStore
	ReportStore
	err error
}

func (f fakeStore) Ping(context.Context) error { return f.err }

func (f fakeStore) ReadRevision(context.Context, string) (*store.Saved, error) { return nil, f.err }

func (f fakeStore) WriteRevision(context.Context, string, int, store.Change) (*store.Saved, error) {
	return nil, f.err
}

func (f fakeStore) Modify(context.Context, string, func(*workspace.Workspace) (bool, error)) (*workspace.Workspace, error) {
	return nil, f.err
}

// A token made by tokenOf is a session of its owner, whatever err is, so that a test of another failure fails where it
// means to; sessions_test.go has its own stores for sessions that cannot be read.
func (f fakeStore) SessionUser(_ context.Context, token string, _ time.Time) (session.Session, bool, error) {
	owner, ok := strings.CutPrefix(token, "session-of:")
	return session.Session{Sub: owner}, ok, nil
}

// No session row, whatever err is; auth_getsession_test.go has a store with rows.
func (f fakeStore) FindSession(context.Context, string) (session.SessionRow, session.UserRow, bool, error) {
	return session.SessionRow{}, session.UserRow{}, false, f.err
}

func (f fakeStore) DeleteSession(context.Context, string) error { return f.err }

func (f fakeStore) DeleteUserSessions(context.Context, string) error { return f.err }

func (f fakeStore) DeleteEndedSessions(context.Context, string, time.Time) error { return f.err }

func (f fakeStore) CreateSession(context.Context, string, time.Time, string, string) (session.SessionRow, error) {
	return session.SessionRow{}, f.err
}

func (f fakeStore) FindUser(context.Context, string) (session.UserRow, bool, error) {
	return session.UserRow{}, false, f.err
}

func (f fakeStore) CreateVerification(context.Context, string, string, time.Time) error { return f.err }

func (f fakeStore) FindVerification(context.Context, string) (string, bool, error) {
	return "", false, f.err
}

func (f fakeStore) DeleteVerification(context.Context, string) error { return f.err }

func (f fakeStore) FindAccount(context.Context, string, string) (string, bool, error) {
	return "", false, f.err
}

func (f fakeStore) FindUserByEmail(context.Context, string) (bool, error) { return false, f.err }

func (f fakeStore) CreateOAuthUser(context.Context, session.UserRow, string, string, string) (session.UserRow, error) {
	return session.UserRow{}, f.err
}

func (f fakeStore) UpdateAccountOnSignIn(context.Context, string, string) error { return f.err }

func (f fakeStore) UpdateUserProfile(context.Context, string, string, *string) error { return f.err }

func (f fakeStore) CreateUser(context.Context, session.UserRow) (session.UserRow, error) {
	return session.UserRow{}, f.err
}

func get(t *testing.T, h http.Handler, method, path string) *httptest.ResponseRecorder {
	t.Helper()
	response := httptest.NewRecorder()
	h.ServeHTTP(response, httptest.NewRequest(method, path, nil))
	return response
}

// /api/health needs no login settings, as checkHealth does not.
func TestHealthOK(t *testing.T) {
	response := get(t, New(Config{Store: fakeStore{}}), http.MethodGet, "/api/health")
	if response.Code != http.StatusOK || response.Body.String() != "{\"status\":\"ok\"}\n" {
		t.Fatalf("response = %d %q", response.Code, response.Body)
	}
	if response.Header().Get("Cache-Control") != "private, no-store" || response.Header().Get("Content-Type") != "application/json; charset=utf-8" {
		t.Fatalf("headers = %v", response.Header())
	}
	checkSecurityHeaders(t, "health", response.Header())
}

// A recorder keeps the body of a HEAD response that a server would drop, so this goes through a real one.
func TestHealthHead(t *testing.T) {
	server := httptest.NewServer(New(Config{Store: fakeStore{}}))
	defer server.Close()
	response, err := server.Client().Head(server.URL + "/api/health")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	body, _ := io.ReadAll(response.Body)
	if response.StatusCode != http.StatusOK || len(body) != 0 || response.Header.Get("Cache-Control") != "private, no-store" ||
		response.Header.Get("Content-Type") != "application/json; charset=utf-8" {
		t.Fatalf("response = %d %q %v", response.StatusCode, body, response.Header)
	}
}

func TestHealthDatabaseDown(t *testing.T) {
	for name, handler := range map[string]http.Handler{
		"refused": New(Config{Store: fakeStore{err: errors.New("connection refused")}}),
		"no URL":  New(Config{}),
	} {
		response := get(t, handler, http.MethodGet, "/api/health")
		if response.Code != http.StatusServiceUnavailable || strings.TrimSpace(response.Body.String()) != `{"error":"databaseUnavailable"}` {
			t.Fatalf("%s: response = %d %s", name, response.Code, response.Body)
		}
	}
}

func TestNotFound(t *testing.T) {
	for _, path := range []string{"/api/nothing", "/api/workspace/", "/api/auth/session", "/api/shares", "/"} {
		response := get(t, New(Config{Store: fakeStore{}}), http.MethodGet, path)
		if response.Code != http.StatusNotFound || response.Body.String() != "{\"error\":\"notFound\"}\n" {
			t.Fatalf("%s: response = %d %s", path, response.Code, response.Body)
		}
	}
	response := get(t, NotFound(), http.MethodPut, "/api/workspace")
	if response.Code != http.StatusNotFound || response.Body.String() != "{\"error\":\"notFound\"}\n" {
		t.Fatalf("NotFound: response = %d %s", response.Code, response.Body)
	}
	checkSecurityHeaders(t, "NotFound", response.Header())
}
