package auth

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// The OAuth state of a login that went to its provider, kept as Better Auth 1.7.28 keeps it with typle-r's settings
// (storeStateStrategy "database", the default): generateState of better-auth/dist/oauth2/state.mjs and
// generateGenericState of better-auth/dist/state.mjs.

// StateLifetime is how long a login may take at its provider: the state's expiresAt and its verification row's are
// 10 minutes after the start (6e5 ms).
const StateLifetime = 10 * time.Minute

// stateCookieSeconds is the state cookie's maxAge (300).
const stateCookieSeconds = 300

// randomAlphabet is generateRandomString's (createRandomStringGenerator("a-z", "0-9", "A-Z", "-_")): 64 characters.
const randomAlphabet = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-_"

// randomString is generateRandomString(size) of better-auth/dist/crypto/random.mjs. 64 divides 256, so one random byte
// picks one character without bias.
func randomString(size int) string {
	out := make([]byte, size)
	if _, err := rand.Read(out); err != nil {
		panic(err) // The system's random source failing is not something a login can go on without.
	}
	for i, b := range out {
		out[i] = randomAlphabet[b&63]
	}
	return string(out)
}

// StateIdentifier is the verification row's identifier of a state: getAuthStateVerificationIdentifier of
// @better-auth/core/utils/state.
func StateIdentifier(state string) string { return "auth-state:" + state }

// StateCookie is the cookie that carries the state, signed, for the callback to check it against the query:
// createAuthCookie("state", { maxAge: 300 }), with typle-r's attributes (session.Cookie).
func StateCookie(secure bool) session.Cookie {
	prefix := ""
	if secure {
		prefix = "__Secure-"
	}
	maxAge := stateCookieSeconds
	return session.Cookie{Name: prefix + "better-auth.state", Path: "/", MaxAge: &maxAge, HTTPOnly: true, Secure: secure, SameSite: "Lax"}
}

// Param is a name and a value in their order: a query parameter, or a member of a JSON object (Value is then the
// member's JSON).
type Param struct{ Name, Value string }

// StateData is the stateData of generateState with the oauthState generateGenericState adds: what the verification row
// holds, as JSON. Extra is the body's additionalData, members of JSON in their order, spread before the rest
// ({...additionalData, callbackURL, ...}). link and serverContext are never set in typle-r (no account linking, no
// addOAuthServerContext), so they are not here.
type StateData struct {
	CallbackURL   string  `json:"callbackURL"`
	CodeVerifier  string  `json:"codeVerifier"`
	ErrorURL      string  `json:"errorURL,omitempty"`
	NewUserURL    string  `json:"newUserURL,omitempty"`
	ExpiresAt     int64   `json:"expiresAt"`
	RequestSignUp *bool   `json:"requestSignUp,omitempty"`
	IDTokenNonce  string  `json:"idTokenNonce,omitempty"`
	OAuthState    string  `json:"oauthState,omitempty"`
	Extra         []Param `json:"-"`
}

// MarshalJSON writes the state as JSON.stringify({...additionalData, callbackURL, codeVerifier, errorURL, newUserURL,
// link, serverContext, expiresAt, requestSignUp, idTokenNonce, oauthState}) does: a member of additionalData of a
// state key keeps its place with the state's value, or is dropped when the state's value is undefined (which
// JSON.stringify leaves out); the state's other keys follow in their order.
func (d StateData) MarshalJSON() ([]byte, error) {
	members := append([]Param(nil), d.Extra...)
	put := func(name string, value any, defined bool) {
		at := -1
		for i, m := range members {
			if m.Name == name {
				at = i
				break
			}
		}
		if !defined {
			if at >= 0 {
				members = append(members[:at], members[at+1:]...)
			}
			return
		}
		encoded, _ := marshal(value)
		if at >= 0 {
			members[at].Value = encoded
		} else {
			members = append(members, Param{name, encoded})
		}
	}
	put("callbackURL", d.CallbackURL, true)
	put("codeVerifier", d.CodeVerifier, true)
	put("errorURL", d.ErrorURL, d.ErrorURL != "")
	put("newUserURL", d.NewUserURL, d.NewUserURL != "")
	put("link", nil, false)
	put("serverContext", nil, false)
	put("expiresAt", d.ExpiresAt, true)
	put("requestSignUp", d.RequestSignUp, d.RequestSignUp != nil)
	put("idTokenNonce", d.IDTokenNonce, d.IDTokenNonce != "")
	put("oauthState", d.OAuthState, d.OAuthState != "")

	var out bytes.Buffer
	out.WriteByte('{')
	for i, m := range members {
		if i > 0 {
			out.WriteByte(',')
		}
		name, _ := marshal(m.Name)
		out.WriteString(name)
		out.WriteByte(':')
		out.WriteString(m.Value)
	}
	out.WriteByte('}')
	return out.Bytes(), nil
}

// marshal is JSON as JSON.stringify writes it: & < > as they are.
func marshal(v any) (string, error) {
	var b bytes.Buffer
	encoder := json.NewEncoder(&b)
	encoder.SetEscapeHTML(false)
	if err := encoder.Encode(v); err != nil {
		return "", err
	}
	return string(bytes.TrimSuffix(b.Bytes(), []byte("\n"))), nil
}

// StateRequest is what a login start asks of its state: the body's callbackURL (already defaulted to AUTH_URL),
// errorCallbackURL, newUserCallbackURL, requestSignUp and additionalData, and whether the provider binds its ID token
// to the login with a nonce (generateIdTokenNonce: Sparklingstadt ID does, GitHub does not).
type StateRequest struct {
	CallbackURL, ErrorURL, NewUserURL string
	RequestSignUp                     *bool
	AdditionalData                    []Param
	Nonce                             bool
}

// NewState is generateState and generateGenericState less their writes: a state of 32 random characters, a PKCE code
// verifier of 128, the ID token nonce of 32 when asked, and the state's end 10 minutes from now. The caller stores the
// data as the verification row StateIdentifier(state) and sets StateCookie to the signed state.
func NewState(request StateRequest, now time.Time) (state string, data StateData) {
	data = StateData{
		CallbackURL: request.CallbackURL, CodeVerifier: randomString(128), ErrorURL: request.ErrorURL, NewUserURL: request.NewUserURL,
		ExpiresAt: now.Add(StateLifetime).UnixMilli(), RequestSignUp: request.RequestSignUp, Extra: request.AdditionalData,
	}
	if request.Nonce {
		data.IDTokenNonce = randomString(32)
	}
	state = randomString(32)
	data.OAuthState = state
	return state, data
}
