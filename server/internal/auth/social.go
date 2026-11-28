package auth

import (
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"net/url"
	"strings"
)

// The authorization URL a GitHub or Sparklingstadt ID login goes to, as createAuthorizationURL of
// @better-auth/core/dist/oauth2/create-authorization-url.mjs builds it for the github provider
// (@better-auth/core/dist/social-providers/github.mjs) and for genericOAuth's provider (better-auth/dist/plugins/
// generic-oauth/index.mjs) with typle-r's settings (src/server/betterAuth.ts).

// The providers' ids, which name their callbacks (/api/auth/callback/<id>).
const (
	ProviderGitHub = "github"
	ProviderSID    = "sid" // SID_PROVIDER_ID of src/server/sidLogin.ts
)

// SIDScopes are the Sparklingstadt ID login's scopes (sidProvider in src/server/betterAuth.ts). GitHub has none
// (disableDefaultScope).
var SIDScopes = []string{"openid", "email", "profile"}

// ReservedAuthorizationParams are RESERVED_AUTHORIZATION_PARAMS: names additionalParams may not set.
var ReservedAuthorizationParams = []string{"state", "client_id", "redirect_uri", "response_type", "code_challenge", "code_challenge_method", "nonce", "scope"}

// IsReservedAuthorizationParam reports whether name is one of ReservedAuthorizationParams.
func IsReservedAuthorizationParam(name string) bool {
	for _, reserved := range ReservedAuthorizationParams {
		if name == reserved {
			return true
		}
	}
	return false
}

// CallbackURL is the redirect_uri of a provider: `${ctx.context.baseURL}/callback/<id>`, where the context's base URL
// is AUTH_URL with the base path /api/auth.
func CallbackURL(baseURL, provider string) string {
	return strings.TrimRight(baseURL, "/") + "/api/auth/callback/" + provider
}

// CodeChallenge is the PKCE S256 challenge of a code verifier (generateCodeChallenge of
// @better-auth/core/dist/oauth2/utils.mjs): base64url of its SHA-256, without padding.
func CodeChallenge(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

// AuthorizationRequest is what createAuthorizationURL is given. Empty fields are not sent; AdditionalParams are set
// last, in their order, those of ReservedAuthorizationParams skipped.
type AuthorizationRequest struct {
	Endpoint, ClientID, State string
	Scopes                    []string
	RedirectURI               string
	LoginHint, Nonce          string
	CodeVerifier              string
	AdditionalParams          []Param
}

// AuthorizationURL is createAuthorizationURL: response_type=code, client_id, state, scope (joined by spaces, not sent
// when there is none), redirect_uri, login_hint, nonce, code_challenge_method=S256 and code_challenge, then the
// additional parameters, each set as URLSearchParams.set sets it (a name already there keeps its place and takes the
// new value). They are added to the endpoint's own query as withQueryParams does: its pairs of a name set here are
// dropped, the rest kept as they were written.
func AuthorizationURL(r AuthorizationRequest) (string, error) {
	endpoint, err := url.Parse(r.Endpoint)
	if err != nil || !endpoint.IsAbs() || endpoint.Host == "" {
		return "", errors.New("auth: the authorization endpoint is not an absolute URL")
	}
	var params searchParams
	params.set("response_type", "code")
	params.set("client_id", r.ClientID)
	params.set("state", r.State)
	if len(r.Scopes) > 0 {
		params.set("scope", strings.Join(r.Scopes, " "))
	}
	params.set("redirect_uri", r.RedirectURI)
	if r.LoginHint != "" {
		params.set("login_hint", r.LoginHint)
	}
	if r.Nonce != "" {
		params.set("nonce", r.Nonce)
	}
	if r.CodeVerifier != "" {
		params.set("code_challenge_method", "S256")
		params.set("code_challenge", CodeChallenge(r.CodeVerifier))
	}
	for _, p := range r.AdditionalParams {
		if !IsReservedAuthorizationParam(p.Name) {
			params.set(p.Name, p.Value)
		}
	}

	var kept []string
	if endpoint.RawQuery != "" {
		for _, pair := range strings.Split(endpoint.RawQuery, "&") {
			name, _, _ := strings.Cut(pair, "=")
			if pair == "" || !params.has(DecodeFormComponent(name)) {
				kept = append(kept, pair)
			}
		}
	}
	if added := params.encode(); added != "" {
		kept = append(kept, added)
	}
	endpoint.RawQuery = strings.Join(kept, "&")
	endpoint.ForceQuery = false
	return endpoint.String(), nil
}

// searchParams is a URLSearchParams of distinct names, in their order.
type searchParams []Param

func (s *searchParams) set(name, value string) {
	for i := range *s {
		if (*s)[i].Name == name {
			(*s)[i].Value = value
			return
		}
	}
	*s = append(*s, Param{name, value})
}

func (s searchParams) has(name string) bool {
	for _, p := range s {
		if p.Name == name {
			return true
		}
	}
	return false
}

func (s searchParams) encode() string {
	pairs := make([]string, len(s))
	for i, p := range s {
		pairs[i] = EncodeFormComponent(p.Name) + "=" + EncodeFormComponent(p.Value)
	}
	return strings.Join(pairs, "&")
}

// EncodeFormComponent is the application/x-www-form-urlencoded serializer URLSearchParams writes with: every byte of
// the UTF-8 but A-Z a-z 0-9 * - . _ percent-encoded, and a space written as +.
func EncodeFormComponent(s string) string {
	const hex = "0123456789ABCDEF"
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch {
		case c >= 'A' && c <= 'Z', c >= 'a' && c <= 'z', c >= '0' && c <= '9', c == '*', c == '-', c == '.', c == '_':
			b.WriteByte(c)
		case c == ' ':
			b.WriteByte('+')
		default:
			b.WriteByte('%')
			b.WriteByte(hex[c>>4])
			b.WriteByte(hex[c&15])
		}
	}
	return b.String()
}

// DecodeFormComponent is the application/x-www-form-urlencoded parser's decoding of a name or a value, as
// URLSearchParams reads it: + is a space, and a % not followed by two hex digits is kept as it is.
func DecodeFormComponent(s string) string {
	s = strings.ReplaceAll(s, "+", " ")
	if !strings.Contains(s, "%") {
		return s
	}
	out := make([]byte, 0, len(s))
	for i := 0; i < len(s); i++ {
		if s[i] == '%' && i+2 < len(s) && isHex(s[i+1]) && isHex(s[i+2]) {
			out = append(out, unhex(s[i+1])<<4|unhex(s[i+2]))
			i += 2
			continue
		}
		out = append(out, s[i])
	}
	return strings.ToValidUTF8(string(out), "�")
}

func isHex(c byte) bool {
	return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F'
}

func unhex(c byte) byte {
	switch {
	case c >= '0' && c <= '9':
		return c - '0'
	case c >= 'a' && c <= 'f':
		return c - 'a' + 10
	}
	return c - 'A' + 10
}
