package web

import (
	"net/http"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
)

// demoLogin is POST /api/auth/sign-in/demo (src/server/demoLogin.ts): the shared demo account's login, a session of 2
// days. The first time the user is made, Config.DemoCreated is called (the demo account gets its sample without waiting
// for the day's reset).
func (s *server) demoLogin(w http.ResponseWriter, r *http.Request) {
	s.signIn(w, r, auth.DemoUser, auth.DemoSession, "auth.sign-in.demo", s.config.DemoCreated)
}
