package auth

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"math"
	"net/http"
	"regexp"
	"strconv"
	"strings"
)

// The GitHub login's callback, as the github provider of @better-auth/core/dist/social-providers/github.mjs answers it
// with typle-r's settings (src/server/betterAuth.ts: disableDefaultScope, overrideUserInfoOnSignIn, and mapProfileToUser
// from githubUser of src/server/authUser.ts).

// GithubProfile is what a login reads of GitHub's /user answer. AccountID is String(profile.id), the account row's
// account_id; Name and AvatarURL are nil when the profile has none (a non-string avatar_url is taken as none).
type GithubProfile struct {
	AccountID string
	Login     string
	Name      *string
	AvatarURL *string
}

var (
	// ErrProfileThrows is a profile githubUser throws on (it calls trim on what is no string): the callback is then
	// answered as better-call answers an error that is no APIError, 500 without a body.
	ErrProfileThrows = errors.New("auth: githubUser cannot read this GitHub profile")
	// ErrNoAccountID is a profile without an id (resolveOAuthAccountKey: OAUTH_ACCOUNT_SUBJECT_INVALID):
	// unable_to_get_user_info.
	ErrNoAccountID = errors.New("auth: the profile has no account id")
	// ErrNoUser is a /user request GitHub did not answer with 2xx (getUserInfo returns null): unable_to_get_user_info.
	ErrNoUser = errors.New("auth: GitHub did not answer the profile")
)

// DecodeGithubProfile reads GitHub's /user answer as getUserInfo and githubUser do.
func DecodeGithubProfile(body []byte) (GithubProfile, error) {
	value, isJSON := decodeJSValue(body)
	fields, isObject := value.(map[string]any)
	if !isJSON || !isObject {
		// profile.login.trim() of what has no login (or profile.email of null) throws.
		return GithubProfile{}, ErrProfileThrows
	}
	var p GithubProfile
	switch name := fields["name"].(type) {
	case nil:
	case string:
		p.Name = &name
	default:
		return GithubProfile{}, ErrProfileThrows // profile.name?.trim() of a name that is no string
	}
	if p.Name == nil || trimJS(*p.Name) == "" {
		login, ok := fields["login"].(string)
		if !ok {
			return GithubProfile{}, ErrProfileThrows
		}
		p.Login = login
	} else {
		p.Login, _ = fields["login"].(string)
	}
	if avatar, ok := fields["avatar_url"].(string); ok {
		p.AvatarURL = &avatar
	}
	id, present := fields["id"]
	p.AccountID = jsString(id, present)
	if trimJS(p.AccountID) == "" || p.AccountID == "undefined" || p.AccountID == "null" {
		return GithubProfile{}, ErrNoAccountID
	}
	return p, nil
}

// GithubUser is githubUser: the user github:<id>, named by the profile's name or, when that is blank, its login (both
// trimmed), with the profile's picture.
func GithubUser(p GithubProfile) (id, name, image string) {
	id = "github:" + p.AccountID
	if p.Name != nil && trimJS(*p.Name) != "" {
		name = trimJS(*p.Name)
	} else {
		name = trimJS(p.Login)
	}
	if p.AvatarURL != nil {
		image = *p.AvatarURL
	}
	return id, name, image
}

// ExchangeGithubCode is the github provider's validateAuthorizationCode: a POST of the code to GitHub's token endpoint
// (authorizationCodeRequest with client_secret_post: grant_type, code, code_verifier, redirect_uri, client_id,
// client_secret; Accept: application/json), refusing a redirect. It answers the access token as the profile request
// sends it (String(access_token)) and the account's scope (TokenScope), and ok false when the code was not taken (an
// answer that is not 2xx, is not an object, or has an error; or no answer): invalid_code.
func ExchangeGithubCode(ctx context.Context, client *http.Client, endpoint string, c OAuthClient, code, codeVerifier, redirectURI string) (accessToken, scope string, ok bool) {
	var form searchParams
	form.set("grant_type", "authorization_code")
	form.set("code", code)
	if codeVerifier != "" {
		form.set("code_verifier", codeVerifier)
	}
	form.set("redirect_uri", redirectURI)
	form.set("client_id", c.ID)
	form.set("client_secret", c.Secret)
	value, answered, err := providerFetch(ctx, client, http.MethodPost, endpoint, form.encode())
	if err != nil || !answered {
		return "", "", false
	}
	switch data := value.(type) {
	case map[string]any:
		if _, failed := data["error"]; failed {
			return "", "", false
		}
		token, present := data["access_token"]
		return jsString(token, present), TokenScope(data), true
	case []any:
		return "undefined", "", true
	}
	return "", "", false // "error" in null, a string, a number or a boolean throws
}

// FetchGithubUser is the github provider's getUserInfo: GitHub's /user with the access token (User-Agent: better-auth),
// read by DecodeGithubProfile. An answer that is not 2xx is ErrNoUser; no answer at all is an error betterFetch throws
// (500). The provider then reads /user/emails, which typle-r does not use (no scope asks for it, and mapProfileToUser
// replaces the address): it is not asked.
func FetchGithubUser(ctx context.Context, client *http.Client, endpoint, accessToken string) (GithubProfile, error) {
	headers := http.Header{"User-Agent": {"better-auth"}, "Authorization": {"Bearer " + accessToken}}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return GithubProfile{}, err
	}
	request.Header = headers
	response, err := httpClient(client).Do(request)
	if err != nil {
		return GithubProfile{}, err
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return GithubProfile{}, err
	}
	if response.StatusCode < 200 || response.StatusCode > 299 {
		return GithubProfile{}, ErrNoUser
	}
	if !parsedAsJSON(response) {
		return GithubProfile{}, ErrProfileThrows // a text profile has no login
	}
	return DecodeGithubProfile(body)
}

func httpClient(client *http.Client) *http.Client {
	if client == nil {
		return http.DefaultClient
	}
	return client
}

// jsonType is better-fetch's JSON_RE: a media type better-fetch parses as JSON (as it does an answer without one).
var jsonType = regexp.MustCompile(`(?i)^application/(?:[\w!#$%&*.^` + "`" + `~-]*\+)?json$`)

// parsedAsJSON is whether better-fetch parses an answer as JSON: one without a Content-Type, or of a JSON media type.
func parsedAsJSON(response *http.Response) bool {
	contentType := response.Header.Get("Content-Type")
	if contentType == "" {
		return true
	}
	mediaType, _, _ := strings.Cut(contentType, ";")
	return jsonType.MatchString(strings.TrimSpace(mediaType))
}

// providerFetch is fetchRefusingRedirects (betterFetch with redirect: "manual") of a form body to a provider's token
// endpoint, with Content-Type application/x-www-form-urlencoded and Accept application/json.
// value is the answer as better-fetch reads it (JSON, or the text when it is not JSON), answered whether it was 2xx. A
// redirect is refused (an error, as is no answer).
func providerFetch(ctx context.Context, client *http.Client, method, endpoint, body string) (value any, answered bool, err error) {
	request, err := http.NewRequestWithContext(ctx, method, endpoint, strings.NewReader(body))
	if err != nil {
		return nil, false, err
	}
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("Accept", "application/json")
	c := *httpClient(client)
	c.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	response, err := c.Do(request)
	if err != nil {
		return nil, false, err
	}
	defer response.Body.Close()
	switch response.StatusCode {
	case 301, 302, 303, 307, 308:
		return nil, false, errors.New("auth: the OAuth endpoint " + endpoint + " returned an HTTP redirect")
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return nil, false, err
	}
	value = string(data)
	if parsedAsJSON(response) {
		if parsed, ok := decodeJSValue(data); ok {
			value = parsed
		}
	}
	return value, response.StatusCode >= 200 && response.StatusCode <= 299, nil
}

// decodeJSValue is JSON.parse: ok false when data is not one JSON value. Numbers are json.Number.
func decodeJSValue(data []byte) (any, bool) {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	var value any
	if err := decoder.Decode(&value); err != nil || decoder.More() {
		return nil, false
	}
	if _, err := decoder.Token(); err != io.EOF {
		return nil, false
	}
	return value, true
}

// jsString is JavaScript's String() of a JSON value (present false: undefined).
func jsString(value any, present bool) string {
	if !present {
		return "undefined"
	}
	switch v := value.(type) {
	case nil:
		return "null"
	case string:
		return v
	case bool:
		return strconv.FormatBool(v)
	case json.Number:
		f, err := v.Float64()
		if err != nil {
			return v.String()
		}
		return jsNumber(f)
	case float64:
		return jsNumber(v)
	case []any:
		parts := make([]string, len(v))
		for i, item := range v {
			if item != nil {
				parts[i] = jsString(item, true)
			}
		}
		return strings.Join(parts, ",")
	}
	return "[object Object]"
}

// jsNumber is Number.prototype.toString(): the shortest digits, as a decimal from 1e-6 up to 1e21, else with an
// exponent written e+21 or e-7.
func jsNumber(f float64) string {
	if math.IsInf(f, 0) || math.IsNaN(f) {
		return strconv.FormatFloat(f, 'g', -1, 64)
	}
	if abs := math.Abs(f); abs == 0 || abs >= 1e-6 && abs < 1e21 {
		return strconv.FormatFloat(f, 'f', -1, 64)
	}
	s := strconv.FormatFloat(f, 'e', -1, 64)
	mantissa, exponent, _ := strings.Cut(s, "e")
	sign, digits := exponent[:1], strings.TrimLeft(exponent[1:], "0")
	return mantissa + "e" + sign + digits
}
