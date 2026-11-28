package web

import (
	"net/http"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
)

// localLogin is POST /api/auth/sign-in/local (src/server/localLogin.ts): the made-up login for development on this
// machine, which signs in as github:0 for 30 days. Where it is off auth.PathAllowed has answered 404 already.
func (s *server) localLogin(w http.ResponseWriter, r *http.Request) {
	s.signIn(w, r, auth.LocalUser, auth.LocalSession, "auth.sign-in.local", nil)
}
