package web

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/mail"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
	"github.com/sparklingstadt/typle-backends/server/internal/workspace"
)

// The weekly report mail: who gets it (src/server/weeklyReportSettings.ts) and the daily run that sends it
// (src/server/weeklyReportRun.ts).

const (
	reportsPath = "/api/weekly-report/send"
	// reportsBudget is how long a run begins with new accounts (BUDGET_MS), and reportsTimeout how long all of its work
	// may take: under the route's maxDuration of 300 s.
	reportsBudget  = 240 * time.Second
	reportsTimeout = 290 * time.Second
)

// reportSetting is /api/account/weekly-report (answerReportSetting): GET reads whether the signed-in account gets the
// report, PUT saves the time zone and the language of the screen, and enabled when it is given. 404 where the app sends
// no mail, 403 for the other logins.
func (s *server) reportSetting(w http.ResponseWriter, r *http.Request) {
	write := r.Method == http.MethodPut
	switch {
	case s.config.Mail == nil:
		refuse(w, http.StatusNotFound, "notFound")
		return
	case !s.loginReady():
		refuse(w, http.StatusServiceUnavailable, "authUnavailable")
		return
	case write && (!s.sameOrigin(r) || !jsonContent(r)):
		refuse(w, http.StatusForbidden, "forbiddenRequest")
		return
	}
	user, ok := s.signedIn(w, r, false)
	if !ok {
		return
	}
	if !auth.IsEmailAccount(user.Sub) {
		refuse(w, http.StatusForbidden, "forbiddenRequest")
		return
	}
	var on bool
	var err error
	if write {
		change, ok := readReportChange(r)
		if !ok {
			refuse(w, http.StatusBadRequest, "invalidWorkspace")
			return
		}
		on, err = s.config.Store.SaveReport(r.Context(), user.Sub, change.enabled, mail.LocaleOf(header(r, "Cookie")), change.timeZone,
			workspace.LastEndedWeek(s.now(), change.zone))
	} else {
		on, err = s.config.Store.ReportEnabled(r.Context(), user.Sub)
	}
	if err != nil {
		s.report(r, err, "weeklyReport.setting")
		refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
		return
	}
	reply(w, http.StatusOK, map[string]bool{"enabled": on})
}

// reportChange is the body of a PUT. timeZone is nil, and zone UTC, for one that is not known.
type reportChange struct {
	enabled  *bool
	timeZone *string
	zone     *time.Location
}

// readReportChange is readChange: exactly timeZone, and enabled when it is to change. A time zone that is not known is
// taken only with enabled: turning the report off must work in every browser.
func readReportChange(r *http.Request) (change reportChange, ok bool) {
	fields, err := readObject(r, maxBodyBytes)
	if err != nil {
		return change, false
	}
	for name := range fields {
		if name != "timeZone" && name != "enabled" {
			return change, false
		}
	}
	var name *string
	if json.Unmarshal(fields["timeZone"], &name) != nil || name == nil {
		return change, false
	}
	if raw, given := fields["enabled"]; given && (json.Unmarshal(raw, &change.enabled) != nil || change.enabled == nil) {
		return change, false
	}
	if zone, known := workspace.TimeZone(*name); known {
		change.timeZone, change.zone = name, zone
		return change, true
	}
	change.zone = time.UTC
	return change, change.enabled != nil
}

var stopToken = regexp.MustCompile(`^(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$`)

// unsubscribe is /api/unsubscribe?token=… (answerUnsubscribe), the List-Unsubscribe URL of the mail. A mail program
// POSTs to it by itself (RFC 8058), so it asks for neither the app's Origin nor a session: the token is the permission,
// and all it can do is stop these mails. GET changes nothing and leads to the page with the button.
func (s *server) unsubscribe(w http.ResponseWriter, r *http.Request) {
	token, _ := queryValue(r, "token").(string)
	if values, repeated := queryValue(r, "token").([]any); repeated {
		token, _ = values[0].(string)
	}
	if !stopToken.MatchString(token) {
		refuse(w, http.StatusBadRequest, "forbiddenRequest")
		return
	}
	if r.Method == http.MethodPost {
		err := errNoSessions
		if s.config.Store != nil {
			err = s.config.Store.StopReports(r.Context(), token)
		}
		if err != nil {
			s.report(r, err, "weeklyReport.unsubscribe")
			refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
			return
		}
	}
	w.Header().Set("Cache-Control", "private, no-store")
	if r.Method == http.MethodGet {
		w.Header().Set("Location", "/unsubscribe#token="+token)
		w.WriteHeader(http.StatusSeeOther)
		return
	}
	w.WriteHeader(http.StatusOK)
}

// reportsRun is what a run did (RunResult): mails sent, weeks without practice, accounts that failed, and whether some
// were left for the next run.
type reportsRun struct {
	Sent   int  `json:"sent"`
	Empty  int  `json:"empty"`
	Failed int  `json:"failed"`
	Left   bool `json:"left"`
}

// sendReports is GET /api/weekly-report/send (answerWeeklyReports), which Vercel Cron calls every day with
// `Authorization: Bearer <CRON_SECRET>`: 401 without that secret, 404 where the app sends no mail, else the run.
func (s *server) sendReports(w http.ResponseWriter, r *http.Request) {
	if !cronAuthorized(header(r, "Authorization"), s.config.CronSecret) {
		refuse(w, http.StatusUnauthorized, "loginRequired")
		return
	}
	if s.config.Mail == nil {
		refuse(w, http.StatusNotFound, "notFound")
		return
	}
	// The server gives other answers a minute.
	_ = http.NewResponseController(w).SetWriteDeadline(time.Now().Add(reportsTimeout + 10*time.Second))
	var run reportsRun
	err := errNoSessions
	if s.config.Store != nil && s.loginReady() {
		run, err = s.runReports(r)
	}
	if err != nil {
		s.report(r, err, "weeklyReport.send")
		refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
		return
	}
	reply(w, http.StatusOK, run)
}

// runReports is sendWeeklyReports: it mails the latest week that is over where the reader is, to those who have not had
// it, so the time zones behind Japan, the mails over the day's cap and those Resend refused are left to the next run.
func (s *server) runReports(r *http.Request) (run reportsRun, err error) {
	now, until := s.now(), time.Now().Add(reportsBudget)
	// No time zone is more than a day ahead of UTC, so no week that is over anywhere starts later than this.
	due, err := s.config.Store.DueReports(r.Context(), workspace.AddDays(now.UTC().Format("2006-01-02"), -6))
	if err != nil {
		return run, err
	}
	for _, account := range due {
		zone, ok := workspace.TimeZone(account.TimeZone)
		if !ok {
			run.Failed++
			s.report(r, errors.New("a saved time zone is not known"), "weeklyReport.mail")
			continue
		}
		week := workspace.LastEndedWeek(now, zone)
		if week <= account.LastWeek {
			continue
		}
		if !time.Now().Before(until) {
			run.Left = true
			break
		}
		stop, err := s.reportTo(r.Context(), account, week, zone, now, &run)
		if err != nil {
			run.Failed++
			s.report(r, err, "weeklyReport.mail")
		}
		if stop {
			run.Left = true
			break
		}
	}
	return run, nil
}

// reportTo mails account its report of week, and counts what it did in run. stop is whether the run is to end: the mails
// of the day are used up, or Resend takes no more for now.
func (s *server) reportTo(ctx context.Context, account store.DueReport, week string, zone *time.Location, now time.Time, run *reportsRun) (stop bool, err error) {
	db := s.config.Store
	report, err := s.reportOf(ctx, account.Owner, week, zone)
	if err != nil {
		return false, err
	}
	if report == nil {
		moved, err := db.MoveReport(ctx, account.Owner, account.LastWeek, week)
		if moved {
			run.Empty++
		}
		return false, err
	}
	origin := s.origin()
	message := mail.Weekly(report, account.Locale, mail.ReportLinks{Home: origin + "/home", Stop: origin + "/unsubscribe#token=" + account.StopToken,
		OneClick: origin + "/api/unsubscribe?token=" + account.StopToken})
	daily := auth.WeeklyDaily(s.config.MailScope, now)
	if counted, err := db.CountHit(ctx, daily, now); err != nil || !counted {
		return err == nil, err
	}
	// Taken before the mail goes, so that two runs at once cannot both send it.
	if moved, err := db.MoveReport(ctx, account.Owner, account.LastWeek, week); err != nil {
		return false, err
	} else if !moved {
		return false, db.UndoHit(ctx, daily.Key, now)
	}
	err = s.config.Mail.Send(ctx, account.Email, message)
	if err == nil {
		run.Sent++
		return false, nil
	}
	// Not sent for certain: the next day's run tries again. After any other failure it may have arrived, and a week that
	// is missing once is better than one that comes twice.
	var refused *mail.Refused
	if errors.As(err, &refused) {
		if _, back := db.MoveReport(ctx, account.Owner, week, account.LastWeek); back != nil {
			return false, back
		}
		return refused.Status == http.StatusTooManyRequests, err
	}
	return false, err
}

// reportOf is the report of an account's saved data; nil when nothing was practised in the week.
func (s *server) reportOf(ctx context.Context, owner, week string, zone *time.Location) (*workspace.WeeklyReport, error) {
	saved, err := s.config.Store.ReadRevision(ctx, owner)
	if err != nil || saved == nil {
		return nil, err
	}
	decoded, err := workspace.Decode(saved.Lists, saved.Devices, saved.Packs)
	if err != nil {
		return nil, errors.New("the saved workspace cannot be read") // The reason may quote the account's data.
	}
	return workspace.Weekly(decoded.Lists, week, zone), nil
}
