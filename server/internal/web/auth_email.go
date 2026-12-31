package web

import (
	"context"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/mail"
	"github.com/sparklingstadt/typle-backends/server/internal/password"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
	"github.com/sparklingstadt/typle-backends/server/internal/store"
)

// The login with an email address and a password: Better Auth's endpoints (better-auth/dist/api/routes/sign-up.mjs,
// sign-in.mjs, password.mjs, email-verification.mjs and update-user.mjs) with the hooks typle-r puts around them and the
// endpoint it adds (src/server/emailLogin.ts). No answer tells whether an address has an account. For each request the
// order is: the body and its origin (authPost), the hook before, the body schema, formCsrf where the endpoint has it,
// the endpoint, the hook after.

// The APIErrors of these endpoints, { message, code } of BASE_ERROR_CODES.
const (
	statusTrue               = `{"status":true}`
	invalidEmail             = `{"message":"Invalid email","code":"INVALID_EMAIL"}`
	invalidPassword          = `{"message":"Invalid password","code":"INVALID_PASSWORD"}`
	invalidToken             = `{"message":"Invalid token","code":"INVALID_TOKEN"}`
	invalidEmailOrPassword   = `{"message":"Invalid email or password","code":"INVALID_EMAIL_OR_PASSWORD"}`
	emailNotVerified         = `{"message":"Email not verified","code":"EMAIL_NOT_VERIFIED"}`
	passwordTooLong          = `{"message":"Password too long","code":"PASSWORD_TOO_LONG"}`
	userNotFound             = `{"message":"User not found","code":"USER_NOT_FOUND"}`
	failedToCreateUser       = `{"message":"Failed to create user","code":"FAILED_TO_CREATE_USER"}`
	credentialNotFound       = `{"message":"Credential account not found","code":"CREDENTIAL_ACCOUNT_NOT_FOUND"}`
	unauthorized             = `{"message":"Unauthorized","code":"UNAUTHORIZED"}`
	weakPassword             = `{"message":"The new password does not meet the rule","code":"WEAK_PASSWORD"}`
	tooManyRequests          = `{"message":"Too many requests"}`
	invalidEmailAddress      = "Invalid email address"
	resendFloor              = 500 * time.Millisecond
	mailTimeout              = 30 * time.Second
	resetIdentifier          = "reset-password:"
	resetTokenLength         = 24
	unknownTokenVerification = "dummy-verification-token"
)

// emailRequest is one request to the email login: what its handlers share.
type emailRequest struct {
	*server
	w         http.ResponseWriter
	r         *http.Request
	body      authBody
	answer    authAnswer
	operation string
	now       time.Time
	ip        string
}

// emailPost reads the request of an endpoint of the email login. It answers the request unless ok.
func (s *server) emailPost(w http.ResponseWriter, r *http.Request, operation string, form bool) (q *emailRequest, ok bool) {
	if !s.authReady(w, r) {
		return nil, false
	}
	q = &emailRequest{server: s, w: w, r: r, operation: operation, now: s.now(), ip: auth.LimitIP(header(r, "X-Forwarded-For"))}
	if s.config.Store == nil {
		q.broke(errNoSessions)
		return nil, false
	}
	q.body, ok = s.authPostOf(w, r, form)
	return q, ok
}

// reply answers with status and body, and the cookies set so far, which an APIError keeps too.
func (q *emailRequest) reply(status int, body string) { q.answer.write(q.w, status, body) }

// broke reports err and answers as better-call answers an error that is no APIError: 500 without a body or a cookie.
func (q *emailRequest) broke(err error) {
	q.report(q.r, err, q.operation)
	q.w.WriteHeader(http.StatusInternalServerError)
}

func (q *emailRequest) ctx() context.Context { return q.r.Context() }

// text is the body's field name when it is a string.
func (q *emailRequest) text(name string) (string, bool) {
	value, ok := q.body.object()[name].(string)
	return value, ok
}

// address is the first thing the hook before looks at: the address of the body, trimmed and lower-cased. It answers the
// request when the body has none.
func (q *emailRequest) address() (email string, ok bool) {
	text, _ := q.text("email")
	if email = auth.RealEmail(text); email == "" {
		q.reply(http.StatusBadRequest, invalidEmail)
	}
	return email, email != ""
}

// blocked is which limit refused an attempt.
type blocked int

const (
	allowed blocked = iota
	byClient
	byAddress
)

// reserve counts a hit of the client and one of the address: which of the two refused it.
func (q *emailRequest) reserve(client, address auth.Limit) (blocked, error) {
	if counted, err := q.config.Store.CountHit(q.ctx(), client, q.now); err != nil || !counted {
		return byClient, err
	}
	if counted, err := q.config.Store.CountHit(q.ctx(), address, q.now); err != nil || counted {
		return allowed, err
	}
	// A blocked address does not use up the client's share.
	return byAddress, q.config.Store.UndoHit(q.ctx(), client.Key, q.now)
}

// forgive takes an attempt that turned out right back from the limits of failed logins.
func (q *emailRequest) forgive(email string) error {
	if err := q.config.Store.ClearHits(q.ctx(), auth.LoginFailEmail(email).Key); err != nil {
		return err
	}
	return q.config.Store.UndoHit(q.ctx(), auth.LoginFailIP(q.ip).Key, q.now)
}

func (s *server) origin() string { return normalizedOrigin(s.config.BaseURL.String()) }

// send sends the mail beside the answer (Config.Background), counted in the day's cap of all mail first. What it logs
// names neither the address nor the link.
func (q *emailRequest) send(to string, m mail.Mail) {
	s, r := q.server, q.r.WithContext(context.WithoutCancel(q.r.Context()))
	work := func() {
		ctx, cancel := context.WithTimeout(context.Background(), mailTimeout)
		defer cancel()
		now := s.now()
		counted, err := s.config.Store.CountHit(ctx, auth.MailDaily(s.config.MailScope, now), now)
		if err == nil && !counted {
			err = errors.New("the mails of the day are used up")
		}
		if err == nil {
			err = s.config.Mail.Send(ctx, to, m)
		}
		if err == nil {
			err = s.config.Store.PruneLimits(ctx, now)
		}
		if err != nil {
			s.report(r, err, "auth.mail")
		}
	}
	if s.config.Background != nil {
		s.config.Background(work)
	} else {
		go work()
	}
}

func (q *emailRequest) locale() string { return mail.LocaleOf(header(q.r, "Cookie")) }

// sendConfirmation is sendVerificationEmail: the link to the app's own page, with the page to come back to.
func (q *emailRequest) sendConfirmation(email, userID string) {
	callback, _ := q.text("callbackURL")
	if callback == "" {
		callback = "/"
	}
	token := auth.ConfirmToken(q.config.Secret, email, userID, q.now)
	q.send(email, mail.Verify(q.locale(), q.origin()+"/verified?returnTo="+session.EncodeURIComponent(auth.ReturnPath(callback))+"#token="+token))
}

// rememberSignup sets the cookie that names the account this browser signed up; "" stands for one that was not made, and
// gets an ID that leads to none, so that the answers look alike.
func (q *emailRequest) rememberSignup(userID string) {
	if userID == "" {
		userID = auth.NewEmailAccountID()
	}
	q.answer.set(session.SetCookie(session.SignupCookie(q.secure()), session.Sign(userID, q.config.Secret)))
}

// mayMail counts a mail that email asks for. It answers the request when the client has had its mails; full is whether
// the address has had its own, when nothing is to be done and the answer must not say so.
func (q *emailRequest) mayMail(email string) (full, ok bool) {
	refusedBy, err := q.reserve(auth.MailIP(q.ip), auth.MailTarget(email))
	switch {
	case err != nil:
		q.broke(err)
	case refusedBy == byClient:
		q.reply(http.StatusTooManyRequests, tooManyRequests)
	default:
		return refusedBy == byAddress, true
	}
	return false, false
}

// expectEmail checks the address against z.email() of a body schema.
func (v *validation) expectEmail(email string) {
	if !auth.ZodEmail(email) {
		v.add("email", invalidEmailAddress)
	}
}

// signUpEmail is POST /api/auth/sign-up/email. An address that has a confirmed account gets a notice instead of a link,
// and an account nobody confirmed is replaced; the answer is the same for all.
func (s *server) signUpEmail(w http.ResponseWriter, r *http.Request) {
	q, ok := s.emailPost(w, r, "auth.sign-up.email", true)
	if !ok {
		return
	}
	email, ok := q.address()
	if !ok {
		return
	}
	// A password that will be refused must not count, nor replace the account below.
	secret, isText := q.text("password")
	if !isText || auth.PasswordProblem(secret) {
		q.reply(http.StatusBadRequest, invalidPassword)
		return
	}
	db := s.config.Store
	if counted, err := db.CountHit(q.ctx(), auth.SignupIP(q.ip), q.now); err != nil {
		q.broke(err)
		return
	} else if !counted {
		q.reply(http.StatusTooManyRequests, tooManyRequests)
		return
	}
	full, ok := q.mayMail(email)
	if !ok {
		return
	}
	if full {
		q.rememberSignup("")
		q.reply(http.StatusOK, statusTrue)
		return
	}
	// An account whose address was never confirmed may be someone else's attempt: it goes with its password and its link.
	if err := db.DeleteUnconfirmed(q.ctx(), email); err != nil {
		q.broke(err)
		return
	}

	var issues validation
	issues.expectEmail(email)
	issues.expect(q.body.object(), "image", "string")
	issues.expect(q.body.object(), "callbackURL", "string")
	issues.expect(q.body.object(), "rememberMe", "boolean")
	if issues.answer(w) || !s.formCsrf(w, r) {
		return
	}
	_, _, taken, err := db.EmailUser(q.ctx(), email)
	if err != nil {
		q.broke(err)
		return
	}
	// Made for an address that has an account too, so that both take as long.
	hash, err := password.Hash(q.ctx(), secret)
	if err != nil {
		q.broke(err)
		return
	}
	id := ""
	if taken {
		q.send(email, mail.Registered(q.locale(), q.origin()+"/signin"))
	} else {
		id = auth.NewEmailAccountID()
		name, _, _ := strings.Cut(email, "@")
		if err := db.CreateEmailUser(q.ctx(), session.UserRow{ID: id, Name: name, Email: email}, hash); err != nil {
			if errors.Is(err, store.ErrUserNotCreated) {
				s.report(r, err, q.operation)
				q.reply(http.StatusUnprocessableEntity, failedToCreateUser)
				return
			}
			q.broke(err)
			return
		}
		q.sendConfirmation(email, id)
	}
	q.rememberSignup(id)
	q.reply(http.StatusOK, statusTrue)
}

// signInEmail is POST /api/auth/sign-in/email. An attempt is counted before the password is checked, so that attempts
// sent together cannot pass the limit, and a right password takes it back.
func (s *server) signInEmail(w http.ResponseWriter, r *http.Request) {
	q, ok := s.emailPost(w, r, "auth.sign-in.email", true)
	if !ok {
		return
	}
	email, ok := q.address()
	if !ok {
		return
	}
	if refusedBy, err := q.reserve(auth.LoginFailIP(q.ip), auth.LoginFailEmail(email)); err != nil {
		q.broke(err)
		return
	} else if refusedBy != allowed {
		q.reply(http.StatusUnauthorized, invalidEmailOrPassword)
		return
	}

	var issues validation
	fields := q.body.object()
	secret, isText := q.text("password")
	if value, present := fields["password"]; !isText {
		issues.add("password", "Invalid input: expected string, received "+jsType(value, present))
	}
	issues.expect(fields, "callbackURL", "string")
	issues.expect(fields, "rememberMe", "boolean")
	if issues.answer(w) || !s.formCsrf(w, r) {
		return
	}
	if !auth.ZodEmail(email) {
		q.reply(http.StatusBadRequest, invalidEmail)
		return
	}
	if auth.PasswordTooLong(secret) {
		q.reply(http.StatusBadRequest, passwordTooLong)
		return
	}
	user, hash, found, err := s.config.Store.EmailUser(q.ctx(), email)
	if err != nil {
		q.broke(err)
		return
	}
	right := false
	if found && hash != "" {
		right, err = password.Verify(q.ctx(), hash, secret)
	} else {
		_, err = password.Hash(q.ctx(), secret) // As long as a check would take.
	}
	if err != nil {
		q.broke(err)
		return
	}
	if !right {
		q.reply(http.StatusUnauthorized, invalidEmailOrPassword)
		return
	}
	if !user.EmailVerified {
		// The password was right, though the address still has to be confirmed.
		if err := q.forgive(email); err != nil {
			q.broke(err)
			return
		}
		q.reply(http.StatusForbidden, emailNotVerified)
		return
	}

	remember, lifetime := true, auth.EmailSession
	if value, given := fields["rememberMe"].(bool); given && !value {
		remember, lifetime = false, auth.UnrememberedSession
	}
	started, err := s.config.Store.CreateSession(q.ctx(), user.ID, q.now.Add(lifetime), s.sessionAddress(r), header(r, "User-Agent"))
	if err == nil {
		err = s.setSessionCookiesAs(r, &q.answer, started, user, q.now, remember)
	}
	var output string
	if err == nil {
		output, err = session.UserOutput(user)
	}
	if err == nil {
		err = q.forgive(email)
	}
	if err != nil {
		q.broke(err)
		return
	}
	callback, _ := q.text("callbackURL")
	target := ""
	if callback != "" {
		w.Header().Set("Location", callback)
	}
	if _, given := fields["callbackURL"]; given {
		quoted, _ := marshalJS(callback)
		target = `"url":` + quoted + `,`
	}
	q.reply(http.StatusOK, `{"redirect":`+strconv.FormatBool(callback != "")+`,"token":"`+started.Token+`",`+target+`"user":`+output+`}`)
}

// sendVerificationEmail is POST /api/auth/send-verification-email, which asks for the link of a sign-up again. The hook
// hides the session of the browser from it, so that a visitor signed in to another account can ask too. It never
// answers in less than half a second, as Better Auth does.
func (s *server) sendVerificationEmail(w http.ResponseWriter, r *http.Request) {
	q, ok := s.emailPost(w, r, "auth.send-verification-email", false)
	if !ok {
		return
	}
	email, ok := q.address()
	if !ok {
		return
	}
	full, ok := q.mayMail(email)
	if !ok {
		return
	}
	if full {
		q.reply(http.StatusOK, statusTrue)
		return
	}
	var issues validation
	issues.expectEmail(email)
	issues.expect(q.body.object(), "callbackURL", "string")
	if issues.answer(w) {
		return
	}
	started := time.Now()
	user, _, found, err := s.config.Store.EmailUser(q.ctx(), email)
	if err != nil {
		q.broke(err)
		return
	}
	if found && !user.EmailVerified {
		q.sendConfirmation(email, user.ID)
	}
	select {
	case <-time.After(resendFloor - time.Since(started)):
	case <-q.ctx().Done():
	}
	q.reply(http.StatusOK, statusTrue)
}

// confirmEmail is POST /api/auth/confirm-email, typle-r's own: it confirms an address with the token of a mailed link and
// signs in. The link only shows who has the mailbox, and someone else may have chosen the password of the account it
// names, so the browser must be the one that signed the account up, or the password must come with the token; else the
// answer asks for it ("password").
func (s *server) confirmEmail(w http.ResponseWriter, r *http.Request) {
	q, ok := s.emailPost(w, r, "auth.confirm-email", false)
	if !ok || !s.formCsrf(w, r) {
		return
	}
	db := s.config.Store
	badLink := func() { q.reply(http.StatusBadRequest, invalidToken) }
	token, _ := q.text("token")
	email, userID, ok := auth.ReadConfirmToken(token, s.config.Secret, q.now)
	if !ok {
		badLink()
		return
	}
	user, found, err := db.FindUser(q.ctx(), userID)
	if err != nil {
		q.broke(err)
		return
	}
	if !found || !auth.IsEmailAccount(user.ID) || user.Email != email {
		badLink()
		return
	}
	if user.EmailVerified {
		q.reply(http.StatusOK, `{"status":"confirmed"}`)
		return
	}

	signup := session.SignupCookie(s.secure())
	if secret, given := q.text("password"); given {
		refusedBy, err := q.reserve(auth.LoginFailIP(q.ip), auth.LoginFailEmail(user.Email))
		hash, right := "", false
		if err == nil && refusedBy == allowed {
			hash, err = db.PasswordHash(q.ctx(), user.ID)
		}
		if err == nil && hash != "" {
			right, err = password.Verify(q.ctx(), hash, secret)
		}
		if err == nil && right {
			err = q.forgive(user.Email)
		}
		if err != nil {
			q.broke(err)
			return
		}
		if !right {
			q.reply(http.StatusUnauthorized, invalidEmailOrPassword)
			return
		}
	} else if signedUp, ok := s.signedCookie(r, signup.Name); !ok || signedUp != user.ID {
		q.reply(http.StatusOK, `{"status":"password"}`)
		return
	}

	// Another sign-up may have replaced the account since it was read.
	if ok, err := db.ConfirmUser(q.ctx(), user.ID); err != nil {
		q.broke(err)
		return
	} else if !ok {
		badLink()
		return
	}
	user.EmailVerified = true
	started, err := db.CreateSession(q.ctx(), user.ID, q.now.Add(auth.EmailSession), s.sessionAddress(r), header(r, "User-Agent"))
	if err == nil {
		err = s.setSessionCookies(r, &q.answer, started, user, q.now)
	}
	if err != nil {
		q.broke(err)
		return
	}
	q.answer.set(session.Expire(signup))
	q.reply(http.StatusOK, `{"status":"signedIn"}`)
}

// requestPasswordReset is POST /api/auth/request-password-reset, which mails the link that sets a new password.
func (s *server) requestPasswordReset(w http.ResponseWriter, r *http.Request) {
	q, ok := s.emailPost(w, r, "auth.request-password-reset", false)
	if !ok {
		return
	}
	email, ok := q.address()
	if !ok {
		return
	}
	full, ok := q.mayMail(email)
	if !ok {
		return
	}
	if full {
		q.reply(http.StatusOK, statusTrue)
		return
	}
	var issues validation
	issues.expectEmail(email)
	issues.expect(q.body.object(), "redirectTo", "string")
	if issues.answer(w) {
		return
	}
	db := s.config.Store
	user, _, found, err := db.EmailUser(q.ctx(), email)
	token := store.GenerateID(resetTokenLength)
	if err == nil && found {
		err = db.CreateVerification(q.ctx(), resetIdentifier+token, user.ID, q.now.Add(auth.ResetLifetime))
	} else if err == nil {
		_, _, err = db.FindVerification(q.ctx(), unknownTokenVerification) // A query for an address without an account too.
	}
	if err != nil {
		q.broke(err)
		return
	}
	if found {
		// The token is in the fragment, which reaches neither a server's logs nor the analytics.
		q.send(user.Email, mail.Reset(q.locale(), q.origin()+"/reset-password#token="+token))
	}
	q.reply(http.StatusOK, statusTrue)
}

// resetPassword is POST /api/auth/reset-password: it sets a new password with the token of a mailed link, once, and ends
// every session of the user. The link reached the address, which confirms it.
func (s *server) resetPassword(w http.ResponseWriter, r *http.Request) {
	q, ok := s.emailPost(w, r, "auth.reset-password", false)
	if !ok {
		return
	}
	secret, isText := q.text("newPassword")
	if !isText || auth.PasswordProblem(secret) {
		q.reply(http.StatusBadRequest, weakPassword)
		return
	}
	var issues validation
	issues.expect(q.body.object(), "token", "string")
	if issues.answer(w) {
		return
	}
	token, _ := q.text("token")
	switch value := queryValue(r, "token").(type) {
	case string:
		if token == "" {
			token = value
		}
	case []any:
		q.reply(http.StatusBadRequest, apiError("[query.token] Invalid input: expected string, received array", "VALIDATION_ERROR"))
		return
	}
	if token == "" {
		q.reply(http.StatusBadRequest, invalidToken)
		return
	}
	db, identifier := s.config.Store, resetIdentifier+token
	userID, ok, err := db.ResetUser(q.ctx(), identifier, q.now)
	if err != nil {
		q.broke(err)
		return
	}
	if !ok {
		q.reply(http.StatusBadRequest, invalidToken)
		return
	}
	user, found, err := db.FindUser(q.ctx(), userID)
	if err != nil {
		q.broke(err)
		return
	}
	if !found {
		q.reply(http.StatusBadRequest, userNotFound)
		return
	}
	hash, err := password.Hash(q.ctx(), secret)
	if err == nil {
		ok, err = db.ResetPassword(q.ctx(), identifier, userID, hash)
	}
	if err == nil && !ok {
		q.reply(http.StatusBadRequest, invalidToken)
		return
	}
	if err == nil {
		_, err = db.ConfirmUser(q.ctx(), userID)
	}
	if err == nil {
		// Its owner may sign in at once after failed attempts.
		err = db.ClearHits(q.ctx(), auth.LoginFailEmail(user.Email).Key)
	}
	if err != nil {
		q.broke(err)
		return
	}
	q.reply(http.StatusOK, statusTrue)
}

// changePassword is POST /api/auth/change-password, for who is signed in with this login. The other sessions always end,
// whatever the request says, and this browser gets a new one. A wrong password counts as a failed login.
func (s *server) changePassword(w http.ResponseWriter, r *http.Request) {
	q, ok := s.emailPost(w, r, "auth.change-password", false)
	if !ok {
		return
	}
	next, isText := q.text("newPassword")
	if !isText || auth.PasswordProblem(next) {
		q.reply(http.StatusBadRequest, weakPassword)
		return
	}
	current, isText := q.text("currentPassword")
	if !isText {
		q.reply(http.StatusBadRequest, invalidPassword)
		return
	}
	user, signedIn := q.sessionUser()
	if !signedIn {
		q.reply(http.StatusUnauthorized, unauthorized)
		return
	}
	mine := auth.IsEmailAccount(user.ID)
	if mine {
		if refusedBy, err := q.reserve(auth.LoginFailIP(q.ip), auth.LoginFailEmail(user.Email)); err != nil {
			q.broke(err)
			return
		} else if refusedBy != allowed {
			q.reply(http.StatusBadRequest, invalidPassword)
			return
		}
	}
	if auth.PasswordTooLong(current) {
		q.reply(http.StatusBadRequest, passwordTooLong)
		return
	}
	db := s.config.Store
	hash, err := db.PasswordHash(q.ctx(), user.ID)
	if err != nil {
		q.broke(err)
		return
	}
	if hash == "" || !mine { // No account of another login has a password.
		q.reply(http.StatusBadRequest, credentialNotFound)
		return
	}
	made, err := password.Hash(q.ctx(), next)
	right := false
	if err == nil {
		right, err = password.Verify(q.ctx(), hash, current)
	}
	if err != nil {
		q.broke(err)
		return
	}
	if !right {
		q.reply(http.StatusBadRequest, invalidPassword)
		return
	}
	started, err := db.ChangePassword(q.ctx(), user.ID, made, q.now.Add(auth.EmailSession), s.sessionAddress(r), header(r, "User-Agent"))
	if err == nil {
		err = s.setSessionCookies(r, &q.answer, started, user, q.now)
	}
	if err == nil {
		err = q.forgive(user.Email)
	}
	if err != nil {
		q.broke(err)
		return
	}
	// Not the token of the new session, which only its HttpOnly cookie holds.
	q.reply(http.StatusOK, statusTrue)
}

// sessionUser is the user the request is signed in as, read from the session's row (getSessionFromCtx with
// disableCookieCache). As there it sets the cookies get-session would: a session that is over is removed from the
// browser, and one that is not has its cache renewed, twice, as the hook and then the endpoint's own middleware read it.
// A database that fails reads as signed out.
func (q *emailRequest) sessionUser() (session.UserRow, bool) {
	tokenCookie, dataCookie, dontCookie := session.Cookies(q.secure(), q.config.CookieCacheSeconds)
	token, signed := q.signedCookie(q.r, tokenCookie.Name)
	if !signed {
		return session.UserRow{}, false
	}
	row, user, found, err := q.config.Store.FindSession(q.ctx(), token)
	if err != nil {
		q.report(q.r, err, q.operation)
		return session.UserRow{}, false
	}
	if !found || row.ExpiresAt.Before(q.now) {
		if found {
			if err := q.config.Store.DeleteSession(q.ctx(), row.Token); err != nil {
				q.report(q.r, err, q.operation)
				return session.UserRow{}, false
			}
		}
		for _, cookie := range []session.Cookie{tokenCookie, dataCookie, dontCookie} {
			q.answer.set(session.Expire(cookie))
		}
		return session.UserRow{}, false
	}
	if _, dontRemember := q.signedCookie(q.r, dontCookie.Name); !dontRemember && !queryFlag(q.r, "disableRefresh") {
		age := time.Duration(q.config.CookieCacheSeconds) * time.Second
		if cache, err := session.EncodeCache(session.CachePayload{Session: row, User: user}, q.config.Secret, age, q.now); err == nil {
			q.answer.set(session.SetCookie(dataCookie, cache))
			q.answer.set(session.SetCookie(dataCookie, cache))
		}
	}
	return user, true
}
