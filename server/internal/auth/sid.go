package auth

import (
	"context"
	"encoding/base64"
	"errors"
	"net/http"
	"regexp"
	"strings"
)

// The Sparklingstadt ID login's callback, as genericOAuth (better-auth/dist/plugins/generic-oauth/index.mjs) answers it
// for typle-r's sidProvider (src/server/betterAuth.ts: pkce, authentication "basic", requireIdTokenVerification,
// overrideUserInfo, getUserInfo from sidAccountInfo of src/server/sidLogin.ts).

// sidSub is SUB of src/server/sidLogin.ts: the form of a sub, as the account ID sid:<sub> takes it.
var sidSub = regexp.MustCompile(`^[a-z0-9]{1,64}$`)

// SidUser is sidUser of src/server/sidLogin.ts: the user sid:<sub> of an ID token's claims, named by its name (trimmed)
// or, when that is blank, by its address before @. An ID whose address is not confirmed (email_verified is not true),
// or whose sub is not of its form, is refused: sidAccountInfo then gives no user, and the login fails with
// unable_to_get_user_info.
func SidUser(claims map[string]any) (id, name string, err error) {
	if claims["email_verified"] != true {
		return "", "", errors.New("auth: Sparklingstadt ID: the address is not confirmed")
	}
	sub, ok := claims["sub"].(string)
	if !ok || !sidSub.MatchString(sub) {
		return "", "", errors.New("auth: Sparklingstadt ID: the sub is not of its form")
	}
	if given, isText := claims["name"].(string); isText {
		name = trimJS(given)
	}
	if name == "" {
		email, _ := claims["email"].(string)
		name, _, _ = strings.Cut(email, "@")
	}
	return "sid:" + sub, name, nil
}

// basicCredentials is encodeBasicCredentials of @better-auth/core/dist/oauth2/basic-credentials.mjs: the client ID and
// secret, each form-urlencoded, joined by a colon, in base64.
func basicCredentials(id, secret string) string {
	return "Basic " + base64.StdEncoding.EncodeToString([]byte(EncodeFormComponent(id)+":"+EncodeFormComponent(secret)))
}

// ExchangeSIDCode is genericOAuth's validateAuthorizationCode: a POST of the code to the token endpoint
// (authorizationCodeRequest with client_secret_basic: grant_type, code, code_verifier and redirect_uri in the body, the
// client in an HTTP Basic Authorization header), refusing a redirect. An answer that is not 2xx, or none, is an error
// (invalid_code). idToken is the answer's id_token, "" when it has none that is a string: the ID token then gives no
// user (unable_to_get_user_info). scope is the account's (TokenScope).
func ExchangeSIDCode(ctx context.Context, client *http.Client, endpoint string, c SIDConfig, code, codeVerifier, redirectURI string) (idToken, scope string, err error) {
	var form searchParams
	form.set("grant_type", "authorization_code")
	form.set("code", code)
	if codeVerifier != "" {
		form.set("code_verifier", codeVerifier)
	}
	form.set("redirect_uri", redirectURI)
	value, answered, err := providerFetch(ctx, client, http.MethodPost, endpoint, form.encode(),
		http.Header{"Authorization": {basicCredentials(c.ID, c.Secret)}}, true)
	if err != nil {
		return "", "", err
	}
	if !answered {
		return "", "", errors.New("auth: the token endpoint refused the code")
	}
	if data, ok := value.(map[string]any); ok {
		idToken, _ = data["id_token"].(string)
		scope = TokenScope(data)
	}
	return idToken, scope, nil
}
