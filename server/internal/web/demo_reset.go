package web

import (
	"context"
	"crypto/subtle"
	"errors"
	"net/http"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
	"github.com/sparklingstadt/typle-backends/server/internal/workspace"
)

// Putting the shared demo account back to its sample, every day at 4:00 in Japan (vercel.json's cron calls
// GET /api/demo/reset at 19:00 UTC), as src/server/demoReset.ts does.

// resetAttempts is how many times a reset is tried when a visitor's save comes between its read and its write.
const resetAttempts = 3

// ResetDemo is resetDemoWorkspace of src/server/demoReset.ts: it writes the demo sample over the demo account's workspace
// as a save would, so that its records become the sample's, and the revision goes up, never back to 1, so that a screen
// still open on the old data gets a conflict and reads it again. The live sessions are left alone (a visitor stays
// signed in and sees the sample on the next read); ended ones are deleted, as Better Auth deletes one only when it is
// read again and the demo's are many and short. It returns the revision it saved.
func ResetDemo(ctx context.Context, st Store, now time.Time) (revision int, err error) {
	owner := auth.DemoUser.ID
	if err := st.DeleteEndedSessions(ctx, owner, now); err != nil {
		return 0, err
	}
	lists, packs, devices, interests, err := workspace.DemoWorkspace(now)
	if err != nil {
		return 0, err
	}
	change := store.Change{Lists: lists, Packs: packs, Devices: devices, Interests: interests,
		HasLists: true, HasPacks: true, HasDevices: true, HasInterests: true}
	for attempt := 1; ; attempt++ {
		saved, err := st.ReadRevision(ctx, owner)
		if err != nil {
			return 0, err
		}
		current := 0
		if saved != nil {
			current = saved.Revision
		}
		written, err := st.WriteRevision(ctx, owner, current, change)
		if err == nil {
			return written.Revision, nil
		}
		if !errors.Is(err, store.ErrConflict) || attempt >= resetAttempts {
			return 0, err
		}
	}
}

// cronAuthorized is cronAuthorized of demoReset.ts: whether authorization is `Bearer <secret>`, compared in constant
// time. A blank secret matches nothing.
func cronAuthorized(authorization, secret string) bool {
	if secret == "" || authorization == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(authorization), []byte("Bearer "+secret)) == 1
}

// demoReset is GET /api/demo/reset (answerDemoReset), which Vercel Cron calls with `Authorization: Bearer <CRON_SECRET>`:
// 401 without that secret, 404 while the demo login is off, else the reset and the revision it saved.
func (s *server) demoReset(w http.ResponseWriter, r *http.Request) {
	if !cronAuthorized(header(r, "Authorization"), s.config.CronSecret) {
		refuse(w, http.StatusUnauthorized, "loginRequired")
		return
	}
	if !s.config.DemoLogin {
		refuse(w, http.StatusNotFound, "notFound")
		return
	}
	if s.config.Store == nil {
		s.report(r, errNoSessions, "demo.reset")
		refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
		return
	}
	revision, err := ResetDemo(r.Context(), s.config.Store, s.now())
	if err != nil {
		s.report(r, err, "demo.reset")
		refuse(w, http.StatusServiceUnavailable, "databaseUnavailable")
		return
	}
	reply(w, http.StatusOK, map[string]int{"revision": revision})
}
