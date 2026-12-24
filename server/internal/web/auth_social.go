package web

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"

	"github.com/sparklingstadt/typle-backends/server/internal/auth"
	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// providerNotFound is BASE_ERROR_CODES.PROVIDER_NOT_FOUND.
const providerNotFound = `{"message":"Provider not found","code":"PROVIDER_NOT_FOUND"}`

// socialBody is the body of POST /api/auth/sign-in/social once socialSignInBodySchema (better-auth/dist/api/routes/
// sign-in.mjs) accepts it. idToken is not here: typle-r refuses it before the schema is read.
type socialBody struct {
	provider                                          string
	callbackURL, errorCallbackURL, newUserCallbackURL string
	disableRedirect                                   bool
	scopes                                            []string
	requestSignUp                                     *bool
	loginHint                                         string
	additionalParams, additionalData                  []auth.Param
}

// decodeJS is a JSON value as JSON.parse gives it, numbers kept as written.
func decodeJS(raw string) any {
	decoder := json.NewDecoder(strings.NewReader(raw))
	decoder.UseNumber()
	var value any
	_ = decoder.Decode(&value)
	return value
}

// validateSocialBody is socialSignInBodySchema, its fields checked in its order: callbackURL, newUserCallbackURL,
// errorCallbackURL, provider (any string), disableRedirect, scopes, requestSignUp, loginHint, additionalParams (a
// record of strings without RESERVED_AUTHORIZATION_PARAMS) and additionalData (a record).
func validateSocialBody(body authBody) (socialBody, validation) {
	var issues validation
	var out socialBody
	if !issues.expectObject(body, false) {
		return out, issues
	}
	fields, raw := body.object(), body.fields
	issues.expect(fields, "callbackURL", "string")
	issues.expect(fields, "newUserCallbackURL", "string")
	issues.expect(fields, "errorCallbackURL", "string")
	out.callbackURL, _ = fields["callbackURL"].(string)
	out.newUserCallbackURL, _ = fields["newUserCallbackURL"].(string)
	out.errorCallbackURL, _ = fields["errorCallbackURL"].(string)

	provider, isString := fields["provider"].(string)
	if !isString {
		issues.add("provider", "Invalid input")
	}
	out.provider = provider

	issues.expect(fields, "disableRedirect", "boolean")
	out.disableRedirect, _ = fields["disableRedirect"].(bool)

	if value, present := fields["scopes"]; present {
		if list, isList := value.([]any); !isList {
			issues.add("scopes", "Invalid input: expected array, received "+jsType(value, true))
		} else {
			for i, scope := range list {
				if text, isText := scope.(string); isText {
					out.scopes = append(out.scopes, text)
				} else {
					issues.add("scopes."+strconv.Itoa(i), "Invalid input: expected string, received "+jsType(scope, true))
				}
			}
		}
	}

	issues.expect(fields, "requestSignUp", "boolean")
	if yes, isBool := fields["requestSignUp"].(bool); isBool {
		out.requestSignUp = &yes
	}
	issues.expect(fields, "loginHint", "string")
	out.loginHint, _ = fields["loginHint"].(string)

	if params, present := raw["additionalParams"]; present {
		entries, isRecord := jsEntries(params)
		if !isRecord {
			issues.add("additionalParams", "Invalid input: expected record, received "+jsType(decodeJS(string(params)), true))
		}
		valid := true
		for _, entry := range entries {
			value := decodeJS(entry.Value)
			text, isText := value.(string)
			if !isText {
				issues.add("additionalParams."+entry.Name, "Invalid input: expected string, received "+jsType(value, true))
				valid = false
				continue
			}
			out.additionalParams = append(out.additionalParams, auth.Param{Name: entry.Name, Value: text})
		}
		if valid {
			for _, entry := range entries {
				if auth.IsReservedAuthorizationParam(entry.Name) {
					issues.add("additionalParams", "additionalParams cannot include reserved OAuth parameters: "+
						strings.Join(auth.ReservedAuthorizationParams, ", "))
					break
				}
			}
		}
	}

	if data, present := raw["additionalData"]; present {
		entries, isRecord := jsEntries(data)
		if !isRecord {
			issues.add("additionalData", "Invalid input: expected record, received "+jsType(decodeJS(string(data)), true))
		}
		out.additionalData = entries
	}
	return out, issues
}

// signInSocial is POST /api/auth/sign-in/social (signInSocial of better-auth/dist/api/routes/sign-in.mjs) for typle-r's
// one provider, GitHub (github, when AUTH_GITHUB_ID and AUTH_GITHUB_SECRET are set). In Better Auth's order:
//
//   - the body is read and originCheckMiddleware checks the origin and the redirects (authPost);
//   - the before hook of authPaths (src/server/authPaths.ts) refuses a body with an idToken (400);
//   - the body schema (400 VALIDATION_ERROR);
//   - a provider that is not configured is 404 PROVIDER_NOT_FOUND;
//   - the state is made (auth.NewState): the signed state cookie, then its verification row (a database that fails is
//     500 without a body or any cookie, as better-call answers an error that is no APIError);
//   - the answer is { url, redirect } with the provider's authorization URL, also in Location unless disableRedirect.
func (s *server) signInSocial(w http.ResponseWriter, r *http.Request) {
	if !s.authReady(w, r) {
		return
	}
	if s.config.Store == nil {
		// Without a database Better Auth (prismaAdapter) does not start either.
		s.report(r, errNoSessions, "auth.sign-in.social")
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	body, ok := s.authPost(w, r)
	if !ok {
		return
	}
	fields := body.object()
	if _, hasIDToken := fields["idToken"]; hasIDToken {
		(&authAnswer{}).write(w, http.StatusBadRequest, apiError("A login starts at the provider", ""))
		return
	}
	in, issues := validateSocialBody(body)
	if issues.answer(w) {
		return
	}

	if in.provider != auth.ProviderGitHub || s.config.GitHub == nil {
		(&authAnswer{}).write(w, http.StatusNotFound, providerNotFound)
		return
	}
	// disableDefaultScope: only the scopes the body asks for.
	request := auth.AuthorizationRequest{
		Endpoint: s.config.GitHubEndpoints.Authorize, ClientID: s.config.GitHub.ID, Scopes: in.scopes,
		RedirectURI: auth.CallbackURL(s.config.BaseURL.String(), in.provider), LoginHint: in.loginHint, AdditionalParams: in.additionalParams,
	}

	callbackURL := in.callbackURL
	if callbackURL == "" {
		callbackURL = s.config.BaseURL.String() // c.body?.callbackURL || c.context.options.baseURL
	}
	now := s.now()
	state, data := auth.NewState(auth.StateRequest{
		CallbackURL: callbackURL, ErrorURL: in.errorCallbackURL, NewUserURL: in.newUserCallbackURL, RequestSignUp: in.requestSignUp,
		AdditionalData: in.additionalData,
	}, now)
	var answer authAnswer
	answer.set(session.SetCookie(auth.StateCookie(s.secure()), session.Sign(state, s.config.Secret)))
	value, err := json.Marshal(data)
	if err == nil {
		err = s.config.Store.CreateVerification(r.Context(), auth.StateIdentifier(state), string(value), now.Add(auth.StateLifetime))
	}
	if err != nil {
		// generateState returns generateGenericState's promise without awaiting it, so its try/catch never turns the
		// database's error into the APIError "Unable to create verification": the error is no APIError, and better-call's
		// router answers 500 without a body, dropping the headers (the state cookie with them).
		s.report(r, err, "auth.sign-in.social")
		w.WriteHeader(http.StatusInternalServerError)
		return
	}

	request.State, request.CodeVerifier = state, data.CodeVerifier
	location, err := auth.AuthorizationURL(request)
	if err != nil {
		// new URL() of a bad endpoint throws a TypeError, which is no APIError: 500 without a body.
		s.report(r, err, "auth.sign-in.social")
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	if !in.disableRedirect {
		w.Header().Set("Location", location)
	}
	quoted, _ := marshalJS(location)
	answer.write(w, http.StatusOK, `{"url":`+quoted+`,"redirect":`+strconv.FormatBool(!in.disableRedirect)+`}`)
}
