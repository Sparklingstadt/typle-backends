package auth

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/url"
	"strings"
)

// What the OAuth callback (GET /api/auth/callback/<provider>, callbackOAuth of better-auth/dist/api/routes/callback.mjs)
// needs besides the providers: its error codes, the state read back from its verification row, and the error page's URL.

// The codes a failed callback sends the browser back with (?error=<code>): OAUTH_CALLBACK_ERROR_CODES of
// better-auth/dist/oauth2/errors.mjs, the state's (parseState of better-auth/dist/oauth2/state.mjs), and those
// handleOAuthUserInfo returns as text with its spaces made underscores.
const (
	ErrorStateNotFound          = "state_not_found"
	ErrorStateMismatch          = "state_mismatch"
	ErrorInternalServer         = "internal_server_error"
	ErrorInvalidCallbackRequest = "invalid_callback_request"
	ErrorNoCode                 = "no_code"
	ErrorProviderNotFound       = "oauth_provider_not_found"
	ErrorIssuerMismatch         = "issuer_mismatch"
	ErrorInvalidCode            = "invalid_code"
	ErrorNonceBindingMissing    = "nonce_binding_missing"
	ErrorUnableToGetUserInfo    = "unable_to_get_user_info"
	ErrorNoCallbackURL          = "no_callback_url"
	ErrorAccountNotLinked       = "account_not_linked"     // "account not linked"
	ErrorUnableToLinkAccount    = "unable_to_link_account" // "unable to link account": an account row of no user
	ErrorUnableToCreateUser     = "unable_to_create_user"  // "unable to create user"
)

// ErrStateSecurityMismatch is the StateError state_security_mismatch: the row's oauthState, or the state cookie, is not
// the callback's state. The callback answers it as state_mismatch, at the state's own errorURL.
var ErrStateSecurityMismatch = errors.New("auth: state mismatch: OAuth state parameter does not match stored state")

// ParseStateData is stateDataSchema.parse(JSON.parse(value)) of parseGenericState (better-auth/dist/state.mjs) for a
// verification row of the state state: callbackURL, codeVerifier and expiresAt (a number) are required, errorURL,
// newUserURL, oauthState and idTokenNonce are strings when present, requestSignUp a boolean. Members of the request's
// additionalData are let through (z.looseObject) and not kept; link and serverContext are never written by typle-r. A
// value that does not parse is an error (the callback's internal_server_error); a row whose oauthState is not state is
// ErrStateSecurityMismatch, with the data read.
func ParseStateData(value, state string) (StateData, error) {
	decoder := json.NewDecoder(strings.NewReader(value))
	decoder.UseNumber()
	var fields map[string]json.RawMessage
	if err := decoder.Decode(&fields); err != nil || fields == nil || decoder.More() {
		return StateData{}, errors.New("auth: the state is not a JSON object")
	}
	var data StateData
	text := func(name string, to *string, required bool) error {
		raw, ok := fields[name]
		if !ok {
			if required {
				return fmt.Errorf("auth: the state has no %s", name)
			}
			return nil
		}
		if err := json.Unmarshal(raw, to); err != nil || bytes.Equal(raw, []byte("null")) {
			return fmt.Errorf("auth: the state's %s is not a string", name)
		}
		return nil
	}
	for _, f := range []struct {
		name     string
		to       *string
		required bool
	}{
		{"callbackURL", &data.CallbackURL, true}, {"codeVerifier", &data.CodeVerifier, true}, {"errorURL", &data.ErrorURL, false},
		{"newUserURL", &data.NewUserURL, false}, {"oauthState", &data.OAuthState, false}, {"idTokenNonce", &data.IDTokenNonce, false},
	} {
		if err := text(f.name, f.to, f.required); err != nil {
			return StateData{}, err
		}
	}
	var expiresAt float64
	if raw, ok := fields["expiresAt"]; !ok || json.Unmarshal(raw, &expiresAt) != nil || bytes.Equal(raw, []byte("null")) {
		return StateData{}, errors.New("auth: the state's expiresAt is not a number")
	}
	// It is compared with Date.now(), a whole number of milliseconds: its floor compares the same.
	data.ExpiresAt = int64(math.Floor(expiresAt))
	if raw, ok := fields["requestSignUp"]; ok {
		var yes bool
		if json.Unmarshal(raw, &yes) != nil || bytes.Equal(raw, []byte("null")) {
			return StateData{}, errors.New("auth: the state's requestSignUp is not a boolean")
		}
		data.RequestSignUp = &yes
	}
	if _, ok := fields["oauthState"]; ok && data.OAuthState != state {
		return data, ErrStateSecurityMismatch
	}
	return data, nil
}

// urlReference is the origin appendQueryParams resolves a path against.
const urlReference = "http://url-reference.invalid"

// AppendQueryParams is appendQueryParams of @better-auth/core/utils/url: input (a path of this site, or an absolute
// URL) with params added to its query after what is there, written as URLSearchParams writes them. The URL is
// normalized as the URL parser does (the host in lower case, dot segments resolved, an empty path of http(s) made /, a
// backslash of the path a slash). A path starting // or /\, or a text that is no URL, is a TypeError: an error.
func AppendQueryParams(input string, params []Param) (string, error) {
	relative := strings.HasPrefix(input, "/")
	if strings.HasPrefix(input, "//") || strings.HasPrefix(input, "/\\") {
		return "", errors.New("auth: expected an absolute or root-relative URL")
	}
	target := input
	if relative {
		target = urlReference + input
	}
	// The path's backslashes are slashes in an http(s) URL.
	end := strings.IndexAny(target, "?#")
	if end < 0 {
		end = len(target)
	}
	parsed, err := url.Parse(target)
	if err != nil || parsed.Scheme == "" || parsed.Opaque != "" && (parsed.Scheme == "http" || parsed.Scheme == "https") {
		return "", fmt.Errorf("auth: %q is no URL", input)
	}
	if parsed.Scheme == "http" || parsed.Scheme == "https" {
		if parsed, err = url.Parse(strings.ReplaceAll(target[:end], "\\", "/") + target[end:]); err != nil || parsed.Host == "" {
			return "", fmt.Errorf("auth: %q is no URL", input)
		}
		parsed.Host = strings.ToLower(parsed.Host)
		if port := parsed.Port(); parsed.Scheme == "http" && port == "80" || parsed.Scheme == "https" && port == "443" {
			parsed.Host = parsed.Hostname()
		}
		if parsed.Path == "" {
			parsed.Path = "/"
		}
		parsed.Path = parsed.ResolveReference(&url.URL{Path: parsed.Path}).Path
		parsed.RawPath = ""
	}
	if relative && parsed.Host != strings.TrimPrefix(urlReference, "http://") {
		return "", errors.New("auth: expected an absolute or root-relative URL")
	}
	var s searchParams
	for _, p := range params {
		s = append(s, p)
	}
	if query := s.encode(); query != "" {
		switch {
		case parsed.RawQuery == "":
			parsed.RawQuery = query
		case strings.HasSuffix(parsed.RawQuery, "&"):
			parsed.RawQuery += query
		default:
			parsed.RawQuery += "&" + query
		}
		parsed.ForceQuery = false
	}
	out := parsed.String()
	if relative {
		out = strings.TrimPrefix(out, urlReference)
	}
	return out, nil
}

// TokenScope is the scope column of a new account row: tokens.scopes?.join(","), where scopes is parseScopeField of the
// token answer's scope (an array's strings, or a string split at whitespace, without empty ones; none otherwise).
func TokenScope(answer map[string]any) string {
	var scopes []string
	switch scope := answer["scope"].(type) {
	case []any:
		for _, item := range scope {
			if s, isText := item.(string); isText && trimJS(s) != "" {
				scopes = append(scopes, trimJS(s))
			}
		}
	case string:
		scopes = strings.FieldsFunc(scope, jsSpace)
	}
	return strings.Join(scopes, ",")
}
