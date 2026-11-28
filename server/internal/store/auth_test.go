package store

import (
	"context"
	"regexp"
	"testing"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

var alphanumeric32 = regexp.MustCompile(`^[A-Za-z0-9]{32}$`)

// A user and its sessions are made and read as Better Auth's internal adapter does: ids and tokens of 32 letters and
// digits, a session found by its token whatever its end (the caller judges that), and signing out of every device
// deleting every row of a user.
func TestUserAndSessionRows(t *testing.T) {
	ctx := context.Background()
	connection, conn := database(t)
	s := open(t, connection)
	id := owner(t, conn)
	t.Cleanup(func() {
		_, _ = conn.Exec(context.Background(), `DELETE FROM typle_auth_users WHERE id = $1`, id)
	})

	image := "https://example.test/a.png"
	user, err := s.CreateUser(ctx, session.UserRow{ID: id, Name: "Alice", Email: id + "@users.invalid", EmailVerified: true, Image: &image})
	if err != nil || user.ID != id || user.Name != "Alice" || !user.EmailVerified || user.Image == nil || *user.Image != image ||
		user.CreatedAt.IsZero() || user.UpdatedAt.IsZero() {
		t.Fatalf("CreateUser = %+v, %v", user, err)
	}
	found, ok, err := s.FindUser(ctx, id)
	if err != nil || !ok || found.ID != user.ID || found.Name != "Alice" || !found.CreatedAt.Equal(user.CreatedAt) {
		t.Fatalf("FindUser = %+v, %v, %v", found, ok, err)
	}
	if _, ok, err := s.FindUser(ctx, id+"x"); err != nil || ok {
		t.Fatalf("FindUser of no one = %v, %v", ok, err)
	}

	expires := time.Now().Add(time.Hour).Truncate(time.Millisecond)
	row, err := s.CreateSession(ctx, id, expires, "203.0.113.5", "Mozilla/5.0")
	if err != nil {
		t.Fatal(err)
	}
	if !alphanumeric32.MatchString(row.ID) || !alphanumeric32.MatchString(row.Token) || row.ID == row.Token ||
		row.UserID != id || !row.ExpiresAt.Equal(expires) || row.CreatedAt.IsZero() || row.UpdatedAt.IsZero() ||
		row.IPAddress == nil || *row.IPAddress != "203.0.113.5" || row.UserAgent == nil || *row.UserAgent != "Mozilla/5.0" {
		t.Fatalf("CreateSession = %+v", row)
	}

	got, gotUser, ok, err := s.FindSession(ctx, row.Token)
	if err != nil || !ok || got.ID != row.ID || got.Token != row.Token || got.UserID != id || !got.ExpiresAt.Equal(expires) ||
		gotUser.ID != id || gotUser.Name != "Alice" {
		t.Fatalf("FindSession = %+v, %+v, %v, %v", got, gotUser, ok, err)
	}
	if _, _, ok, err := s.FindSession(ctx, row.Token+"x"); err != nil || ok {
		t.Fatalf("FindSession of no token = %v, %v", ok, err)
	}

	// An expired row is still found: getSession reads it, answers null and deletes it.
	past, err := s.CreateSession(ctx, id, time.Now().Add(-time.Hour), "", "")
	if err != nil {
		t.Fatal(err)
	}
	if _, _, ok, err := s.FindSession(ctx, past.Token); err != nil || !ok {
		t.Fatalf("FindSession of an expired row = %v, %v", ok, err)
	}

	if err := s.DeleteSession(ctx, past.Token); err != nil {
		t.Fatal(err)
	}
	if _, _, ok, _ := s.FindSession(ctx, past.Token); ok {
		t.Fatal("the deleted session is still found")
	}
	if err := s.DeleteSession(ctx, past.Token); err != nil {
		t.Fatalf("deleting a session twice = %v", err)
	}

	// Ended sessions of a user go, and only those: the live one and other users' stay.
	live, err := s.CreateSession(ctx, id, time.Now().Add(time.Hour), "", "")
	if err != nil {
		t.Fatal(err)
	}
	ended, err := s.CreateSession(ctx, id, time.Now().Add(-time.Hour), "", "")
	if err != nil {
		t.Fatal(err)
	}
	if err := s.DeleteEndedSessions(ctx, id, time.Now()); err != nil {
		t.Fatal(err)
	}
	if _, _, ok, _ := s.FindSession(ctx, ended.Token); ok {
		t.Fatal("an ended session is still found")
	}
	if _, _, ok, _ := s.FindSession(ctx, live.Token); !ok {
		t.Fatal("a live session was deleted")
	}

	if err := s.DeleteUserSessions(ctx, id); err != nil {
		t.Fatal(err)
	}
	if _, _, ok, _ := s.FindSession(ctx, row.Token); ok {
		t.Fatal("a session of the user is still found")
	}
}

func TestGenerateID(t *testing.T) {
	seen := map[string]bool{}
	for i := 0; i < 50; i++ {
		id := GenerateID(32)
		if !alphanumeric32.MatchString(id) || seen[id] {
			t.Fatalf("GenerateID = %q", id)
		}
		seen[id] = true
	}
}

// A login's state is kept as a verification row and taken back once: the newest row of its identifier, whatever its
// end, and every row of the identifier deleted with it.
func TestVerificationRows(t *testing.T) {
	ctx := context.Background()
	connection, _ := database(t)
	s := open(t, connection)
	identifier := "auth-state:" + GenerateID(32)
	t.Cleanup(func() {
		_, _ = s.pool.Exec(context.Background(), `DELETE FROM typle_auth_verifications WHERE identifier = $1`, identifier)
	})

	ended := time.Now().Add(-time.Minute)
	if err := s.CreateVerification(ctx, identifier, `{"old":true}`, ended); err != nil {
		t.Fatal(err)
	}
	time.Sleep(5 * time.Millisecond)
	if err := s.CreateVerification(ctx, identifier, `{"new":true}`, ended); err != nil {
		t.Fatal(err)
	}
	var id string
	var expiresAt time.Time
	if err := s.pool.QueryRow(ctx, `SELECT id, expires_at FROM typle_auth_verifications WHERE identifier = $1 ORDER BY created_at DESC LIMIT 1`,
		identifier).Scan(&id, &expiresAt); err != nil || !alphanumeric32.MatchString(id) || !expiresAt.Equal(ended.Truncate(time.Millisecond)) {
		t.Fatalf("row = %q %v, %v", id, expiresAt, err)
	}

	value, ok, err := s.TakeVerification(ctx, identifier)
	if err != nil || !ok || value != `{"new":true}` {
		t.Fatalf("TakeVerification = %q, %v, %v", value, ok, err)
	}
	if value, ok, err := s.TakeVerification(ctx, identifier); err != nil || ok || value != "" {
		t.Fatalf("TakeVerification again = %q, %v, %v", value, ok, err)
	}
}
