package web

import (
	"errors"
	"net/http"
	"strings"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// callbackParams are the names of the callback's query schema (callbackOAuth of better-auth/dist/api/routes/
// callback.mjs): each an optional string.
var callbackParams = []string{"code", "error", "device_id", "error_description", "state", "user", "iss"}

// errorPage is onAPIError.errorURL of src/server/betterAuth.ts, `${origin}/signin`: where a failed login goes back to
// without an errorCallbackURL of its own (the callback's defaultErrorURL and parseState's errorURL).
func (s *server) errorPage() string {
	return s.config.BaseURL.Scheme + "://" + s.config.BaseURL.Host + "/signin"
}

// callbackUser is the user info a provider's callback gives handleOAuthUserInfo: the account ID, the user it makes or
// names (its address made up from it, as the providers of typle-r give it), the account's scope, and the image (nil:
// none, which leaves the user's as it is).
type callbackUser struct {
	accountID, email, name, scope string
	image                         *string
}

// oauthCallback is GET /api/auth/callback/<provider> (callbackOAuth) for typle-r's GitHub and Sparklingstadt ID logins.
// Every answer but a 500 is a redirect (302, an empty JSON body), with the cookies the endpoint set kept, as Better Auth
// keeps those of an APIError. In Better Auth's order:
//
//   - the query schema (a name given twice: ?error=invalid_callback_request at the error page);
//   - no state: state_not_found;
//   - parseState (parseGenericState of better-auth/dist/state.mjs, with storeStateStrategy "database"): the verification
//     row of the state (none: state_mismatch), its JSON (that does not parse: internal_server_error), its oauthState and
//     the signed state cookie (another: state_mismatch at the state's errorURL), then the state cookie removed and the
//     row deleted (Ruling 6: only once the cookie checks out), then its end (passed: state_mismatch);
//   - from here a failure goes to the state's errorURL (or the error page): the provider's error, no code (no_code), a
//     provider that is not configured (oauth_provider_not_found);
//   - exchangeOAuthCallback: the code for tokens and the user info (github: auth.ExchangeGithubCode and
//     FetchGithubUser; sid: the iss of the redirect, auth.ExchangeSIDCode and the ID token checked against the ID
//     server's keys, then sidUser);
//   - handleOAuthUserInfo (better-auth/dist/oauth2/link-account.mjs) with accountLinking off and the profile copied
//     onto the user at each sign-in (overrideUserInfoOnSignIn), through typle-r's databaseHooks: the account row's user,
//     or a new user and account (none when a user already has the address: account_not_linked), and a session of 30 days;
//   - setSessionCookie, then sidRelogin's after hook (src/server/sidLogin.ts), which removes the relogin cookie of a
//     Sparklingstadt ID login that made a session, and the redirect to newUserCallbackURL (a new user) or callbackURL.
func (s *server) oauthCallback(w http.ResponseWriter, r *http.Request, provider string) {
	if !s.authReady(w, r) {
		return
	}
	if s.config.Store == nil {
		s.report(r, errNoSessions, "auth.callback")
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	var answer authAnswer
	// redirect answers with a redirect to errorURL with ?error=code (and error_description when not empty), as
	// redirectOnError does; an errorURL that is no URL makes appendQueryParams throw a TypeError: 500.
	redirect := func(errorURL, code, description string) {
		params := []auth.Param{{Name: "error", Value: code}}
		if description != "" {
			params = append(params, auth.Param{Name: "error_description", Value: description})
		}
		location, err := auth.AppendQueryParams(errorURL, params)
		if err != nil {
			s.report(r, err, "auth.callback")
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		w.Header().Set("Location", location)
		answer.write(w, http.StatusFound, "")
	}
	failed := func(err error) {
		// An error that is no APIError: better-call answers 500 without a body, dropping the headers.
		s.report(r, err, "auth.callback")
		w.WriteHeader(http.StatusInternalServerError)
	}

	query := map[string]string{}
	for _, name := range callbackParams {
		switch value := queryValue(r, name).(type) {
		case string:
			query[name] = value
		case nil:
		default:
			redirect(s.errorPage(), auth.ErrorInvalidCallbackRequest, "")
			return
		}
	}
	state := query["state"]
	if state == "" {
		redirect(s.errorPage(), auth.ErrorStateNotFound, "")
		return
	}

	// parseState.
	ctx := r.Context()
	identifier := auth.StateIdentifier(state)
	value, found, err := s.config.Store.FindVerification(ctx, identifier)
	if err != nil {
		// Any error but a StateError is internal_server_error at the error page.
		s.report(r, err, "auth.callback")
		redirect(s.errorPage(), auth.ErrorInternalServer, "")
		return
	}
	if !found {
		redirect(s.errorPage(), auth.ErrorStateMismatch, "")
		return
	}
	data, err := auth.ParseStateData(value, state)
	stateErrorURL := func() string {
		if data.ErrorURL != "" {
			return data.ErrorURL
		}
		return s.errorPage()
	}
	if errors.Is(err, auth.ErrStateSecurityMismatch) {
		redirect(stateErrorURL(), auth.ErrorStateMismatch, "")
		return
	}
	if err != nil {
		redirect(s.errorPage(), auth.ErrorInternalServer, "")
		return
	}
	stateCookie := auth.StateCookie(s.secure())
	if signed, ok := s.signedCookie(r, stateCookie.Name); !ok || signed != state {
		redirect(stateErrorURL(), auth.ErrorStateMismatch, "")
		return
	}
	answer.remove(stateCookie.Name)
	answer.set(session.Expire(stateCookie))
	if err := s.config.Store.DeleteVerification(ctx, identifier); err != nil {
		s.report(r, err, "auth.callback")
		redirect(s.errorPage(), auth.ErrorInternalServer, "")
		return
	}
	now := s.now()
	if data.ExpiresAt < now.UnixMilli() {
		redirect(stateErrorURL(), auth.ErrorStateMismatch, "")
		return
	}
	errorURL := stateErrorURL()

	if query["error"] != "" {
		redirect(errorURL, query["error"], query["error_description"])
		return
	}
	code := query["code"]
	if code == "" {
		redirect(errorURL, auth.ErrorNoCode, "")
		return
	}

	// The provider and exchangeOAuthCallback.
	redirectURI := auth.CallbackURL(s.config.BaseURL.String(), provider)
	var user callbackUser
	switch {
	case provider == auth.ProviderGitHub && s.config.GitHub != nil:
		accessToken, scope, ok := auth.ExchangeGithubCode(ctx, s.config.HTTPClient, s.config.GitHubEndpoints.Token, *s.config.GitHub, code,
			data.CodeVerifier, redirectURI)
		if !ok {
			redirect(errorURL, auth.ErrorInvalidCode, "")
			return
		}
		profile, err := auth.FetchGithubUser(ctx, s.config.HTTPClient, s.config.GitHubEndpoints.User, accessToken)
		if errors.Is(err, auth.ErrNoUser) || errors.Is(err, auth.ErrNoAccountID) {
			redirect(errorURL, auth.ErrorUnableToGetUserInfo, "")
			return
		}
		if err != nil {
			failed(err)
			return
		}
		id, name, image := auth.GithubUser(profile)
		user = callbackUser{accountID: profile.AccountID, email: auth.AccountEmail(id), name: name, scope: scope}
		if profile.AvatarURL != nil {
			user.image = &image
		}
	case provider == auth.ProviderSID && s.config.SID != nil:
		discovery, err := auth.LoadSIDDiscovery(ctx, s.config.SID.Issuer, s.config.HTTPClient)
		if err != nil {
			// genericOAuth skips a provider whose discovery fails: it is not found.
			s.report(r, err, "auth.callback.discovery")
			redirect(errorURL, auth.ErrorProviderNotFound, "")
			return
		}
		// RFC 9207: the iss the ID server sends back must be its issuer. requireIdTokenVerification binds the ID token to
		// the login by the state's nonce.
		if iss := query["iss"]; iss != "" && iss != discovery.Issuer {
			redirect(errorURL, auth.ErrorIssuerMismatch, "")
			return
		}
		if data.IDTokenNonce == "" {
			redirect(errorURL, auth.ErrorNonceBindingMissing, "")
			return
		}
		idToken, scope, err := auth.ExchangeSIDCode(ctx, s.config.HTTPClient, discovery.TokenEndpoint, *s.config.SID, code, data.CodeVerifier, redirectURI)
		if err != nil {
			redirect(errorURL, auth.ErrorInvalidCode, "")
			return
		}
		// getUserInfo: an ID token that does not check out (a key set that cannot be fetched among the reasons), or
		// whose claims sidAccountInfo refuses, gives no user. An OpenID provider's algorithms are the discovery's.
		var algorithms []string
		if len(discovery.SigningAlgs) > 0 {
			algorithms = discovery.SigningAlgs
		}
		var id, name string
		var claims map[string]any
		err = errors.New("auth: the token answer has no ID token")
		if idToken != "" {
			claims, err = auth.VerifyRemoteIDToken(ctx, s.config.HTTPClient, discovery.JWKSURI, idToken, discovery.Issuer, s.config.SID.ID,
				data.IDTokenNonce, now, algorithms)
		}
		if err == nil {
			id, name, err = auth.SidUser(claims)
		}
		if err != nil {
			redirect(errorURL, auth.ErrorUnableToGetUserInfo, "")
			return
		}
		user = callbackUser{accountID: claims["sub"].(string), email: auth.AccountEmail(id), name: name, scope: scope}
	default:
		redirect(errorURL, auth.ErrorProviderNotFound, "")
		return
	}
	if data.CallbackURL == "" {
		redirect(errorURL, auth.ErrorNoCallbackURL, "")
		return
	}

	// handleOAuthUserInfo. A query of the account or the user that fails is internal_server_error at the error page; a
	// write that fails is an error that is no APIError (500), but for the new user and account, whose failure is
	// unable_to_create_user.
	store := s.config.Store
	email := strings.ToLower(user.email)
	userID, linked, err := store.FindAccount(ctx, provider, user.accountID)
	if err != nil {
		s.report(r, err, "auth.callback")
		redirect(s.errorPage(), auth.ErrorInternalServer, "")
		return
	}
	var row session.UserRow
	register := !linked
	if linked {
		var found bool
		if row, found, err = store.FindUser(ctx, userID); err != nil {
			s.report(r, err, "auth.callback")
			redirect(s.errorPage(), auth.ErrorInternalServer, "")
			return
		} else if !found {
			// An account row of no user (orphaned): "unable to link account".
			redirect(errorURL, auth.ErrorUnableToLinkAccount, "")
			return
		}
		// The account row is updated with the fresh tokens, which typle-r's hook clears; then the provider's name and
		// image are copied onto the user, which typle-r's hook keeps from changing the address or blanking the name.
		if err := store.UpdateAccountOnSignIn(ctx, provider, user.accountID); err != nil {
			failed(err)
			return
		}
		if err := store.UpdateUserProfile(ctx, row.ID, user.name, user.image); err != nil {
			failed(err)
			return
		}
		if fresh, found, err := store.FindUser(ctx, row.ID); err != nil {
			failed(err)
			return
		} else if found {
			row = fresh
		}
	} else {
		taken, err := store.FindUserByEmail(ctx, email)
		if err != nil {
			s.report(r, err, "auth.callback")
			redirect(s.errorPage(), auth.ErrorInternalServer, "")
			return
		}
		if taken {
			// A user of this address without this account: accountLinking is off, so "account not linked".
			redirect(errorURL, auth.ErrorAccountNotLinked, "")
			return
		}
		// typle-r's user-create hook takes the id back from the made-up address, and throws when it makes none.
		id := auth.AccountIDFromEmail(email)
		if id == "" {
			redirect(errorURL, auth.ErrorUnableToCreateUser, "")
			return
		}
		row, err = store.CreateOAuthUser(ctx, session.UserRow{ID: id, Name: user.name, Email: auth.AccountEmail(id), EmailVerified: true,
			Image: user.image}, provider, user.accountID, user.scope)
		if err != nil {
			s.report(r, err, "auth.callback")
			redirect(errorURL, auth.ErrorUnableToCreateUser, "")
			return
		}
	}
	// A session of session.expiresIn (30 days), as the local login's.
	started, err := store.CreateSession(ctx, row.ID, now.Add(auth.LocalSession), s.sessionAddress(r), header(r, "User-Agent"))
	if err != nil {
		failed(err)
		return
	}
	if err := s.setSessionCookies(r, &answer, started, row, now); err != nil {
		failed(err)
		return
	}
	if provider == auth.ProviderSID && hasReloginCookie(r) {
		answer.set(auth.ReloginExpire(s.secure()))
	}
	location := data.CallbackURL
	if register && data.NewUserURL != "" {
		location = data.NewUserURL
	}
	w.Header().Set("Location", location)
	answer.write(w, http.StatusFound, "")
}
