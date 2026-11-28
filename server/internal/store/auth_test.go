package store

import (
	"context"
	"regexp"
	"strings"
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

// A login's state is kept as a verification row, read back by its callback and deleted once the state cookie checks
// out (parseGenericState): the newest row of its identifier, whatever its end; deleting takes every row of the identifier.
func TestVerificationRows(t *testing.T) {
	ctx := context.Background()
	connection, _ := database(t)
	s := open(t, connection)
	identifier := "auth-state:" + GenerateID(32)
	t.Cleanup(func() {
		_, _ = s.pool.Exec(context.Background(), `DELETE FROM typle_auth_verifications WHERE identifier = $1`, identifier)
	})

	later := time.Now().Add(time.Minute)
	if err := s.CreateVerification(ctx, identifier, `{"old":true}`, later); err != nil {
		t.Fatal(err)
	}
	time.Sleep(5 * time.Millisecond)
	if err := s.CreateVerification(ctx, identifier, `{"new":true}`, later); err != nil {
		t.Fatal(err)
	}
	var id string
	var expiresAt time.Time
	if err := s.pool.QueryRow(ctx, `SELECT id, expires_at FROM typle_auth_verifications WHERE identifier = $1 ORDER BY created_at DESC LIMIT 1`,
		identifier).Scan(&id, &expiresAt); err != nil || !alphanumeric32.MatchString(id) || !expiresAt.Equal(later.Truncate(time.Millisecond)) {
		t.Fatalf("row = %q %v, %v", id, expiresAt, err)
	}

	// Reading leaves the rows: a callback whose state cookie does not check out must not burn the state.
	for i := 0; i < 2; i++ {
		value, ok, err := s.FindVerification(ctx, identifier)
		if err != nil || !ok || value != `{"new":true}` {
			t.Fatalf("FindVerification %d = %q, %v, %v", i, value, ok, err)
		}
	}
	if err := s.DeleteVerification(ctx, identifier); err != nil {
		t.Fatal(err)
	}
	if value, ok, err := s.FindVerification(ctx, identifier); err != nil || ok || value != "" {
		t.Fatalf("FindVerification after the delete = %q, %v, %v", value, ok, err)
	}
	if err := s.DeleteVerification(ctx, identifier); err != nil {
		t.Fatalf("deleting again = %v", err)
	}

	// An ended row is still read (the state's own expiresAt is judged by the caller), and then deleted.
	if err := s.CreateVerification(ctx, identifier, `{"ended":true}`, time.Now().Add(-time.Minute)); err != nil {
		t.Fatal(err)
	}
	if value, ok, err := s.FindVerification(ctx, identifier); err != nil || !ok || value != `{"ended":true}` {
		t.Fatalf("FindVerification of an ended row = %q, %v, %v", value, ok, err)
	}
	if _, ok, err := s.FindVerification(ctx, identifier); err != nil || ok {
		t.Fatalf("the ended row was kept: %v, %v", ok, err)
	}
}

// An OAuth login's account row says which provider account belongs to which user, and keeps none of the provider's
// tokens (NO_TOKENS of typle-r's databaseHooks); its user is made with it, in one transaction.
func TestAccountRows(t *testing.T) {
	ctx := context.Background()
	connection, conn := database(t)
	s := open(t, connection)
	id := owner(t, conn)
	sub := strings.TrimPrefix(id, "go-test:")
	t.Cleanup(func() {
		_, _ = conn.Exec(context.Background(), `DELETE FROM typle_auth_users WHERE id = $1`, id)
	})

	if _, ok, err := s.FindAccount(ctx, "go-test", sub); err != nil || ok {
		t.Fatalf("FindAccount of no account = %v, %v", ok, err)
	}
	if found, err := s.FindUserByEmail(ctx, id+"@users.invalid"); err != nil || found {
		t.Fatalf("FindUserByEmail of no user = %v, %v", found, err)
	}
	image := "https://example.test/a.png"
	user, err := s.CreateOAuthUser(ctx, session.UserRow{ID: id, Name: "Ann", Email: id + "@users.invalid", EmailVerified: true, Image: &image},
		"go-test", sub, "")
	if err != nil || user.ID != id || user.Name != "Ann" || user.CreatedAt.IsZero() {
		t.Fatalf("CreateOAuthUser = %+v, %v", user, err)
	}
	userID, ok, err := s.FindAccount(ctx, "go-test", sub)
	if err != nil || !ok || userID != id {
		t.Fatalf("FindAccount = %q, %v, %v", userID, ok, err)
	}
	if found, err := s.FindUserByEmail(ctx, strings.ToUpper(id)+"@USERS.INVALID"); err != nil || !found {
		t.Fatalf("FindUserByEmail = %v, %v", found, err)
	}
	var accountID, scope string
	var tokens int
	if err := conn.QueryRow(ctx, `SELECT id, scope, num_nonnulls(access_token, refresh_token, id_token, access_token_expires_at,
		refresh_token_expires_at, password) FROM typle_auth_accounts WHERE provider_id = 'go-test' AND account_id = $1`, sub).
		Scan(&accountID, &scope, &tokens); err != nil || !alphanumeric32.MatchString(accountID) || scope != "" || tokens != 0 {
		t.Fatalf("account row = %q %q %d, %v", accountID, scope, tokens, err)
	}

	// A second account of the same provider account is refused; one of another provider for the same user is not.
	if err := s.CreateAccount(ctx, id, "go-test", sub, ""); err == nil {
		t.Fatal("a second row of one provider account was made")
	}
	if err := s.CreateAccount(ctx, id, "go-test-2", sub, "openid,email"); err != nil {
		t.Fatal(err)
	}
	// A user whose account cannot be made is not made either.
	other := id + "x"
	if _, err := s.CreateOAuthUser(ctx, session.UserRow{ID: other, Name: "B", Email: other + "@users.invalid", EmailVerified: true},
		"go-test", sub, ""); err == nil {
		t.Fatal("a user was made with an account row that exists")
	}
	if _, ok, _ := s.FindUser(ctx, other); ok {
		t.Fatal("the user of a refused account was kept")
	}

	// A sign-in updates the account row, still without tokens.
	if _, err := conn.Exec(ctx, `UPDATE typle_auth_accounts SET access_token = 'x', updated_at = now() - interval '1 hour'
		WHERE provider_id = 'go-test' AND account_id = $1`, sub); err != nil {
		t.Fatal(err)
	}
	if err := s.UpdateAccountOnSignIn(ctx, "go-test", sub); err != nil {
		t.Fatal(err)
	}
	var fresh bool
	if err := conn.QueryRow(ctx, `SELECT access_token IS NULL AND updated_at > now() - interval '1 minute' FROM typle_auth_accounts
		WHERE provider_id = 'go-test' AND account_id = $1`, sub).Scan(&fresh); err != nil || !fresh {
		t.Fatalf("account after sign-in: fresh %v, %v", fresh, err)
	}

	// The profile follows the provider: a new name and image; a blank name and no image leave them; the address never
	// changes.
	if err := s.UpdateUserProfile(ctx, id, "Bob", nil); err != nil {
		t.Fatal(err)
	}
	if got, _, _ := s.FindUser(ctx, id); got.Name != "Bob" || got.Image == nil || *got.Image != image || got.Email != id+"@users.invalid" ||
		!got.UpdatedAt.After(user.UpdatedAt) {
		t.Fatalf("after a new name: %+v", got)
	}
	other = "https://example.test/b.png"
	if err := s.UpdateUserProfile(ctx, id, "  ", &other); err != nil {
		t.Fatal(err)
	}
	if got, _, _ := s.FindUser(ctx, id); got.Name != "Bob" || got.Image == nil || *got.Image != other {
		t.Fatalf("after a blank name: %+v", got)
	}
}
