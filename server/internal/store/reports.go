package store

import (
	"context"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
)

// Who gets the weekly report mail (typle_weekly_reports, src/server/weeklyReportSettings.ts and weeklyReportRun.ts).

// ReportEnabled is whether owner gets the report: on unless it was turned off.
func (s *Store) ReportEnabled(ctx context.Context, owner string) (enabled bool, err error) {
	err = s.pool.QueryRow(ctx, `SELECT COALESCE((SELECT enabled FROM typle_weekly_reports WHERE owner_id = $1), true)`, owner).Scan(&enabled)
	return enabled, err
}

// SaveReport is saveReportSetting: it saves the language and time zone of owner, and enabled unless it is nil, and
// returns whether the report is on. week is the latest that is over; a new row, or one turned on again, counts it as
// done. A nil timeZone keeps the saved one, or takes UTC.
func (s *Store) SaveReport(ctx context.Context, owner string, enabled *bool, locale string, timeZone *string, week string) (on bool, err error) {
	err = s.pool.QueryRow(ctx, `INSERT INTO typle_weekly_reports AS r (owner_id, enabled, locale, time_zone, last_week)
		VALUES ($1, COALESCE($2::boolean, true), $3, COALESCE($4::text, 'UTC'), $5)
		ON CONFLICT (owner_id) DO UPDATE SET
			enabled = COALESCE($2::boolean, r.enabled), locale = EXCLUDED.locale, time_zone = COALESCE($4::text, r.time_zone),
			last_week = CASE WHEN $2::boolean AND NOT r.enabled THEN GREATEST(r.last_week, EXCLUDED.last_week) ELSE r.last_week END
		RETURNING r.enabled`, owner, enabled, locale, timeZone, week).Scan(&on)
	return on, err
}

// StopReports is stopReports: it turns off the report whose mail carried token, a UUID; an unknown one changes nothing.
func (s *Store) StopReports(ctx context.Context, token string) error {
	_, err := s.pool.Exec(ctx, `UPDATE typle_weekly_reports SET enabled = false WHERE stop_token = $1::uuid`, token)
	return err
}

// DueReport is an account that may be due a report: its address, and the row that says how to write it.
type DueReport struct{ Owner, Email, Locale, TimeZone, StopToken, LastWeek string }

// DueReports are the accounts with the report on and a confirmed address whose latest week done with is before latest,
// the ones waiting longest first.
func (s *Store) DueReports(ctx context.Context, latest string) ([]DueReport, error) {
	rows, err := s.pool.Query(ctx, `SELECT r.owner_id, u.email, r.locale, r.time_zone, r.stop_token::text, r.last_week
		FROM typle_weekly_reports r JOIN typle_auth_users u ON u.id = r.owner_id
		WHERE r.enabled AND r.last_week < $1 AND starts_with(r.owner_id, $2) AND u.email_verified
		ORDER BY r.last_week, r.created_at`, latest, auth.EmailAccountPrefix)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var due []DueReport
	for rows.Next() {
		var d DueReport
		if err := rows.Scan(&d.Owner, &d.Email, &d.Locale, &d.TimeZone, &d.StopToken, &d.LastWeek); err != nil {
			return nil, err
		}
		due = append(due, d)
	}
	return due, rows.Err()
}

// MoveReport moves owner from one week to another; ok is false when another run did already or the report was turned off.
func (s *Store) MoveReport(ctx context.Context, owner, from, to string) (ok bool, err error) {
	tag, err := s.pool.Exec(ctx, `UPDATE typle_weekly_reports SET last_week = $3 WHERE owner_id = $1 AND enabled AND last_week = $2`, owner, from, to)
	return tag.RowsAffected() > 0, err
}
