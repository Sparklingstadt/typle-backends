package store

import (
	"context"
	"crypto/rand"
	"errors"
	"math/big"
	"strings"
	"time"
	"unicode"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// The rows Better Auth's internal adapter (better-auth/dist/db/internal-adapter.mjs) reads and writes for the login:
// users and sessions. A user's id is the account ID (github:<n>, sid:<sub>), the owner_id of its data.

const idAlphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

// GenerateID is generateId of @better-auth/core/utils/id: size letters and digits (32 when size is not positive), as
// createRandomStringGenerator("a-z", "A-Z", "0-9") writes them.
func GenerateID(size int) string {
	if size <= 0 {
		size = 32
	}
	out := make([]byte, size)
	limit := big.NewInt(int64(len(idAlphabet)))
	for i := range out {
		n, err := rand.Int(rand.Reader, limit)
		if err != nil {
			panic(err) // The system's random source failing is not something a login can go on without.
		}
		out[i] = idAlphabet[n.Int64()]
	}
	return string(out)
}

// dateNow is a date as JavaScript's new Date() has it: to the millisecond, so that it reads back as it was cached.
func dateNow() time.Time { return time.Now().UTC().Truncate(time.Millisecond) }

const sessionColumns = `s.id, s.token, s.user_id, s.expires_at, s.created_at, s.updated_at, s.ip_address, s.user_agent`

const userColumns = `u.id, u.name, u.email, u.email_verified, u.image, u.created_at, u.updated_at`

func scanSession(row pgx.Row, user *session.UserRow, s *session.SessionRow) error {
	dest := []any{&s.ID, &s.Token, &s.UserID, &s.ExpiresAt, &s.CreatedAt, &s.UpdatedAt, &s.IPAddress, &s.UserAgent}
	if user != nil {
		dest = append(dest, &user.ID, &user.Name, &user.Email, &user.EmailVerified, &user.Image, &user.CreatedAt, &user.UpdatedAt)
	}
	return row.Scan(dest...)
}

// FindSession is findSession of the internal adapter: the session row of token and its user's, whatever the session's
// end (getSession judges that). ok is false for a token of no session.
func (s *Store) FindSession(ctx context.Context, token string) (row session.SessionRow, user session.UserRow, ok bool, err error) {
	err = scanSession(s.pool.QueryRow(ctx, `SELECT `+sessionColumns+`, `+userColumns+` FROM typle_auth_sessions s
		JOIN typle_auth_users u ON u.id = s.user_id WHERE s.token = $1`, token), &user, &row)
	if errors.Is(err, pgx.ErrNoRows) {
		return session.SessionRow{}, session.UserRow{}, false, nil
	}
	if err != nil {
		return session.SessionRow{}, session.UserRow{}, false, err
	}
	return row, user, true, nil
}

// DeleteSession is deleteSession: the row of token goes, and nothing happens when there is none.
func (s *Store) DeleteSession(ctx context.Context, token string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM typle_auth_sessions WHERE token = $1`, token)
	return err
}

// DeleteUserSessions is deleteSessions of a user: signing out of every device.
func (s *Store) DeleteUserSessions(ctx context.Context, userID string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM typle_auth_sessions WHERE user_id = $1`, userID)
	return err
}

// DeleteEndedSessions deletes the sessions of userID that ended before now (resetDemoWorkspace in src/server/demoReset.ts:
// Better Auth deletes an ended session only when it is read again).
func (s *Store) DeleteEndedSessions(ctx context.Context, userID string, now time.Time) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM typle_auth_sessions WHERE user_id = $1 AND expires_at < $2`, userID, now)
	return err
}

// CreateSession is createSession of the internal adapter: a row for userID ending at expiresAt, with an id and a token
// of 32 letters and digits each (generateId), made now, and the caller's address and user agent as they are (Better
// Auth writes "" for those it does not know).
func (s *Store) CreateSession(ctx context.Context, userID string, expiresAt time.Time, ip, userAgent string) (session.SessionRow, error) {
	return createSession(ctx, s.pool, userID, expiresAt, ip, userAgent)
}

func createSession(ctx context.Context, db execer, userID string, expiresAt time.Time, ip, userAgent string) (session.SessionRow, error) {
	created := dateNow()
	row := session.SessionRow{
		ID: GenerateID(32), Token: GenerateID(32), UserID: userID, ExpiresAt: expiresAt.UTC().Truncate(time.Millisecond),
		CreatedAt: created, UpdatedAt: created, IPAddress: &ip, UserAgent: &userAgent,
	}
	_, err := db.Exec(ctx, `INSERT INTO typle_auth_sessions (id, token, user_id, expires_at, created_at, updated_at, ip_address, user_agent)
		VALUES ($1, $2, $3, $4, $5, $5, $6, $7)`, row.ID, row.Token, row.UserID, row.ExpiresAt, row.CreatedAt, ip, userAgent)
	if err != nil {
		return session.SessionRow{}, err
	}
	return row, nil
}

// FindUser is the user with this id; ok is false when there is none.
func (s *Store) FindUser(ctx context.Context, id string) (user session.UserRow, ok bool, err error) {
	err = s.pool.QueryRow(ctx, `SELECT `+userColumns+` FROM typle_auth_users u WHERE u.id = $1`, id).
		Scan(&user.ID, &user.Name, &user.Email, &user.EmailVerified, &user.Image, &user.CreatedAt, &user.UpdatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return session.UserRow{}, false, nil
	}
	if err != nil {
		return session.UserRow{}, false, err
	}
	return user, true, nil
}

// CreateUser is createUser of the internal adapter: the row u, made now (createdAt and updatedAt of u are not read),
// and as it is stored.
func (s *Store) CreateUser(ctx context.Context, u session.UserRow) (session.UserRow, error) {
	created := dateNow()
	u.CreatedAt, u.UpdatedAt = created, created
	_, err := s.pool.Exec(ctx, `INSERT INTO typle_auth_users (id, name, email, email_verified, image, created_at, updated_at)
		VALUES ($1, $2, $3, $4, $5, $6, $6)`, u.ID, u.Name, u.Email, u.EmailVerified, u.Image, created)
	if err != nil {
		return session.UserRow{}, err
	}
	return u, nil
}

// The verification rows (typle_auth_verifications) hold a login's OAuth state while the browser is at the provider
// (generateGenericState of better-auth/dist/state.mjs), under the identifier auth.StateIdentifier.

// CreateVerification is createVerificationValue of the internal adapter: a row with an id of 32 letters and digits
// (generateId), made now.
func (s *Store) CreateVerification(ctx context.Context, identifier, value string, expiresAt time.Time) error {
	_, err := s.pool.Exec(ctx, `INSERT INTO typle_auth_verifications (id, identifier, value, expires_at, created_at, updated_at)
		VALUES ($1, $2, $3, $4, $5, $5)`, GenerateID(32), identifier, value, expiresAt.UTC().Truncate(time.Millisecond), dateNow())
	return err
}

// verificationCleanupInterval is VERIFICATION_CLEANUP_INTERVAL_MS: how often a read of a verification deletes every
// row that has ended.
const verificationCleanupInterval = time.Minute

// FindVerification is findVerificationValue of the internal adapter, as the OAuth callback reads its state's row
// (parseGenericState): the newest row of identifier, whatever its end (the state's own expiresAt is judged by the
// caller). ok is false when there is none. As findVerificationValue does after its read, at most once a minute it deletes
// every ended row, and otherwise the ended rows of identifier when the row found has ended.
func (s *Store) FindVerification(ctx context.Context, identifier string) (value string, ok bool, err error) {
	value, _, ok, err = s.findVerification(ctx, identifier)
	return value, ok, err
}

// findVerification is FindVerification with the end of the row it found.
func (s *Store) findVerification(ctx context.Context, identifier string) (value string, expiresAt time.Time, ok bool, err error) {
	err = s.pool.QueryRow(ctx, `SELECT value, expires_at FROM typle_auth_verifications WHERE identifier = $1
		ORDER BY created_at DESC LIMIT 1`, identifier).Scan(&value, &expiresAt)
	found := err == nil
	if errors.Is(err, pgx.ErrNoRows) {
		err = nil
	}
	if err != nil {
		return "", time.Time{}, false, err
	}
	now := time.Now()
	s.cleanup.Lock()
	clean := !now.Before(s.nextCleanup)
	if clean {
		s.nextCleanup = now.Add(verificationCleanupInterval)
	}
	s.cleanup.Unlock()
	switch {
	case clean:
		_, err = s.pool.Exec(ctx, `DELETE FROM typle_auth_verifications WHERE expires_at < $1`, now)
	case found && expiresAt.Before(now):
		_, err = s.pool.Exec(ctx, `DELETE FROM typle_auth_verifications WHERE identifier = $1 AND expires_at < $2`, identifier, now)
	}
	if err != nil {
		return "", time.Time{}, false, err
	}
	return value, expiresAt, found, nil
}

// DeleteVerification is deleteVerificationByIdentifier: every row of identifier goes, which the callback does once the
// state cookie checks out.
func (s *Store) DeleteVerification(ctx context.Context, identifier string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM typle_auth_verifications WHERE identifier = $1`, identifier)
	return err
}

// The account rows (typle_auth_accounts) say which provider account (provider_id, account_id: GitHub's numeric id; the
// Sparklingstadt ID rows made before typle-r v2.72.0 are left as they are) belongs to which user. typle-r keeps none of
// the provider's tokens on them (NO_TOKENS of databaseHooks.account in src/server/betterAuth.ts), so the token columns
// are always NULL.

// FindAccount is the user of the account row of a provider account (findAccountOwnerByKey); ok is false when there is
// no row.
func (s *Store) FindAccount(ctx context.Context, providerID, accountID string) (userID string, ok bool, err error) {
	err = s.pool.QueryRow(ctx, `SELECT user_id FROM typle_auth_accounts WHERE provider_id = $1 AND account_id = $2`,
		providerID, accountID).Scan(&userID)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", false, nil
	}
	if err != nil {
		return "", false, err
	}
	return userID, true, nil
}

// execer is a pool or a transaction.
type execer interface {
	Exec(ctx context.Context, sql string, arguments ...any) (pgconn.CommandTag, error)
}

func createAccount(ctx context.Context, db execer, userID, providerID, accountID, scope string) error {
	created := dateNow()
	_, err := db.Exec(ctx, `INSERT INTO typle_auth_accounts (id, account_id, provider_id, user_id, scope, created_at, updated_at)
		VALUES ($1, $2, $3, $4, $5, $6, $6)`, GenerateID(32), accountID, providerID, userID, scope, created)
	return err
}

// CreateAccount is createAccount of the internal adapter: a row with an id of 32 letters and digits, made now, with the
// scope the token answer granted (its scopes joined by commas, "" for none) and no token.
func (s *Store) CreateAccount(ctx context.Context, userID, providerID, accountID, scope string) error {
	return createAccount(ctx, s.pool, userID, providerID, accountID, scope)
}

// CreateOAuthUser is the sign-up of handleOAuthUserInfo (better-auth/dist/oauth2/link-account.mjs): the user u (as
// CreateUser makes it) and its account row (as CreateAccount), in one transaction (runWithTransaction), so that neither
// is kept without the other.
func (s *Store) CreateOAuthUser(ctx context.Context, u session.UserRow, providerID, accountID, scope string) (session.UserRow, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return session.UserRow{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()
	created := dateNow()
	u.CreatedAt, u.UpdatedAt = created, created
	if _, err := tx.Exec(ctx, `INSERT INTO typle_auth_users (id, name, email, email_verified, image, created_at, updated_at)
		VALUES ($1, $2, $3, $4, $5, $6, $6)`, u.ID, u.Name, u.Email, u.EmailVerified, u.Image, created); err != nil {
		return session.UserRow{}, err
	}
	if err := createAccount(ctx, tx, u.ID, providerID, accountID, scope); err != nil {
		return session.UserRow{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return session.UserRow{}, err
	}
	return u, nil
}

// UpdateAccountOnSignIn is the updateAccount of a sign-in to an account that has its row: the fresh tokens it would
// write are cleared by typle-r's hook, so only updated_at changes (and a token left by anything else is cleared).
func (s *Store) UpdateAccountOnSignIn(ctx context.Context, providerID, accountID string) error {
	_, err := s.pool.Exec(ctx, `UPDATE typle_auth_accounts SET access_token = NULL, refresh_token = NULL, id_token = NULL,
		access_token_expires_at = NULL, refresh_token_expires_at = NULL, updated_at = $3 WHERE provider_id = $1 AND account_id = $2`,
		providerID, accountID, dateNow())
	return err
}

// FindUserByEmail reports whether a user has this address, compared in lower case (findUserByEmail).
func (s *Store) FindUserByEmail(ctx context.Context, email string) (bool, error) {
	var one int
	err := s.pool.QueryRow(ctx, `SELECT 1 FROM typle_auth_users WHERE email = $1`, strings.ToLower(email)).Scan(&one)
	if errors.Is(err, pgx.ErrNoRows) {
		return false, nil
	}
	return err == nil, err
}

// jsSpace is what String.prototype.trim removes: Unicode's spaces and line ends, and U+FEFF, but not U+0085.
func jsSpace(r rune) bool { return r == '\uFEFF' || r != '\u0085' && unicode.IsSpace(r) }

// UpdateUserProfile is the updateUser of a sign-in that copies the provider's name and image onto the user
// (overrideUserInfoOnSignIn), through typle-r's user-update hook: the address (and whether it is confirmed) never
// changes, a blank name leaves the name as it is, and a nil image (none given) leaves the image. updated_at is now.
func (s *Store) UpdateUserProfile(ctx context.Context, userID, name string, image *string) error {
	var newName *string
	if strings.TrimFunc(name, jsSpace) != "" {
		newName = &name
	}
	_, err := s.pool.Exec(ctx, `UPDATE typle_auth_users SET name = COALESCE($2, name), image = CASE WHEN $3 THEN $4 ELSE image END,
		updated_at = $5 WHERE id = $1`, userID, newName, image != nil, image, dateNow())
	return err
}
