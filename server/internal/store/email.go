package store

import (
	"context"
	"errors"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// The rows of the email login: its limits (typle_auth_limits, src/server/limits.ts), and its users with their password,
// which is on the account row of the provider "credential" whose account_id is the user's id.

const credential = "credential"

// CountHit is countHit: it counts one hit of limit at now in a single upsert, and reports whether the hit was recorded.
// A key that is blocked, or has only the limit's reserve left, is left as it is.
func (s *Store) CountHit(ctx context.Context, limit auth.Limit, now time.Time) (counted bool, err error) {
	tag, err := s.pool.Exec(ctx, `INSERT INTO typle_auth_limits AS l (key, count, window_start, blocked_until)
		VALUES ($1, 1, $2::timestamptz, CASE WHEN 1 >= $3::int THEN $2::timestamptz + make_interval(secs => $4::int) END)
		ON CONFLICT (key) DO UPDATE SET
			count = CASE WHEN l.window_start + make_interval(secs => $4::int) <= $2::timestamptz THEN 1 ELSE l.count + 1 END,
			window_start = CASE WHEN l.window_start + make_interval(secs => $4::int) <= $2::timestamptz THEN $2::timestamptz ELSE l.window_start END,
			blocked_until = CASE
				WHEN (CASE WHEN l.window_start + make_interval(secs => $4::int) <= $2::timestamptz THEN 1 ELSE l.count + 1 END) >= $3::int
				THEN $2::timestamptz + make_interval(secs => $4::int) END
		WHERE (l.blocked_until IS NULL OR l.blocked_until <= $2::timestamptz)
			AND (l.count < $5::int OR l.window_start + make_interval(secs => $4::int) <= $2::timestamptz)`,
		limit.Key, now, limit.Max, int(limit.Window/time.Second), limit.Max-limit.Reserve)
	return tag.RowsAffected() > 0, err
}

// UndoHit is undoHit: it takes back one hit of an attempt that turned out not to count. It never lifts a block.
func (s *Store) UndoHit(ctx context.Context, key string, now time.Time) error {
	_, err := s.pool.Exec(ctx, `UPDATE typle_auth_limits SET count = GREATEST(count - 1, 0)
		WHERE key = $1 AND (blocked_until IS NULL OR blocked_until <= $2::timestamptz)`, key, now)
	return err
}

// ClearHits is clearHits: it forgets the hits of key.
func (s *Store) ClearHits(ctx context.Context, key string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM typle_auth_limits WHERE key = $1`, key)
	return err
}

// PruneLimits is pruneLimits: it deletes the rows whose window and block both ended over a day before now.
func (s *Store) PruneLimits(ctx context.Context, now time.Time) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM typle_auth_limits WHERE window_start < $1::timestamptz - interval '2 days'
		AND (blocked_until IS NULL OR blocked_until < $1::timestamptz - interval '1 day')`, now)
	return err
}

// EmailUser is findUserByEmail with the user's password hash, "" when the account has none; ok is false for an address of
// no user.
func (s *Store) EmailUser(ctx context.Context, email string) (user session.UserRow, hash string, ok bool, err error) {
	var password *string
	err = s.pool.QueryRow(ctx, `SELECT `+userColumns+`, a.password FROM typle_auth_users u
		LEFT JOIN typle_auth_accounts a ON a.user_id = u.id AND a.provider_id = $2 AND a.account_id = u.id WHERE u.email = $1`, email, credential).
		Scan(&user.ID, &user.Name, &user.Email, &user.EmailVerified, &user.Image, &user.CreatedAt, &user.UpdatedAt, &password)
	if errors.Is(err, pgx.ErrNoRows) {
		return session.UserRow{}, "", false, nil
	}
	if err != nil {
		return session.UserRow{}, "", false, err
	}
	if password != nil {
		hash = *password
	}
	return user, hash, true, nil
}

// PasswordHash is the password of the user's account row (findCredentialAccount), "" when it has none.
func (s *Store) PasswordHash(ctx context.Context, userID string) (hash string, err error) {
	var password *string
	err = s.pool.QueryRow(ctx, `SELECT password FROM typle_auth_accounts WHERE user_id = $1 AND provider_id = $2 AND account_id = $1`,
		userID, credential).Scan(&password)
	if errors.Is(err, pgx.ErrNoRows) || err == nil && password == nil {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	return *password, nil
}

// DeleteUnconfirmed deletes the account of this login whose address email was never confirmed: a new sign-up replaces
// it, and with it its password and the link sent for it.
func (s *Store) DeleteUnconfirmed(ctx context.Context, email string) error {
	_, err := s.pool.Exec(ctx, `DELETE FROM typle_auth_users WHERE email = $1 AND NOT email_verified AND starts_with(id, $2)`,
		email, auth.EmailAccountPrefix)
	return err
}

// ErrUserNotCreated is a sign-up whose user row could not be made, such as when another made the same address first.
var ErrUserNotCreated = errors.New("the user could not be created")

func insertCredential(ctx context.Context, tx pgx.Tx, userID, hash string) error {
	_, err := tx.Exec(ctx, `INSERT INTO typle_auth_accounts (id, account_id, provider_id, user_id, password, created_at, updated_at)
		VALUES ($1, $2, $3, $2, $4, $5, $5)`, GenerateID(32), userID, credential, hash, dateNow())
	return err
}

// CreateEmailUser makes the user u and its password in one transaction, as signUpEmail does. The error is
// ErrUserNotCreated when the user's own row is the one that fails.
func (s *Store) CreateEmailUser(ctx context.Context, u session.UserRow, hash string) error {
	return pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, `INSERT INTO typle_auth_users (id, name, email, email_verified, image, created_at, updated_at)
			VALUES ($1, $2, $3, $4, $5, $6, $6)`, u.ID, u.Name, u.Email, u.EmailVerified, u.Image, dateNow()); err != nil {
			return errors.Join(ErrUserNotCreated, err)
		}
		return insertCredential(ctx, tx, u.ID, hash)
	})
}

// ConfirmUser marks the user's address as confirmed; ok is false when there is no such user (any more).
func (s *Store) ConfirmUser(ctx context.Context, userID string) (ok bool, err error) {
	tag, err := s.pool.Exec(ctx, `UPDATE typle_auth_users SET email_verified = true, updated_at = $2 WHERE id = $1`, userID, dateNow())
	return tag.RowsAffected() > 0, err
}

// ResetUser is the user a verification row of a reset names; ok is false when there is none or it has ended at now.
func (s *Store) ResetUser(ctx context.Context, identifier string, now time.Time) (userID string, ok bool, err error) {
	userID, expiresAt, ok, err := s.findVerification(ctx, identifier)
	if err != nil || !ok || expiresAt.Before(now) {
		return "", false, err
	}
	return userID, true, nil
}

// errSpent rolls ResetPassword back when the link was used meanwhile.
var errSpent = errors.New("the link was already used")

// ResetPassword is resetCredentialPassword: in one transaction it spends the verification row, ends the user's sessions
// and sets the password. ok is false, and nothing changes, when the row is gone.
func (s *Store) ResetPassword(ctx context.Context, identifier, userID, hash string) (ok bool, err error) {
	err = pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		spent, err := tx.Exec(ctx, `DELETE FROM typle_auth_verifications WHERE identifier = $1`, identifier)
		if err != nil {
			return err
		}
		if spent.RowsAffected() == 0 {
			return errSpent
		}
		if _, err := tx.Exec(ctx, `DELETE FROM typle_auth_sessions WHERE user_id = $1`, userID); err != nil {
			return err
		}
		set, err := tx.Exec(ctx, `UPDATE typle_auth_accounts SET password = $3, updated_at = $4
			WHERE user_id = $1 AND provider_id = $2 AND account_id = $1`, userID, credential, hash, dateNow())
		if err != nil || set.RowsAffected() > 0 {
			return err
		}
		return insertCredential(ctx, tx, userID, hash)
	})
	if errors.Is(err, errSpent) {
		return false, nil
	}
	return err == nil, err
}

// ChangePassword is the write of changePassword with revokeOtherSessions: in one transaction it ends every session of
// the user, sets the password and starts a new session.
func (s *Store) ChangePassword(ctx context.Context, userID, hash string, expiresAt time.Time, ip, userAgent string) (row session.SessionRow, err error) {
	err = pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, `DELETE FROM typle_auth_sessions WHERE user_id = $1`, userID); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `UPDATE typle_auth_accounts SET password = $3, updated_at = $4
			WHERE user_id = $1 AND provider_id = $2 AND account_id = $1`, userID, credential, hash, dateNow()); err != nil {
			return err
		}
		row, err = createSession(ctx, tx, userID, expiresAt, ip, userAgent)
		return err
	})
	return row, err
}
