package auth

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
)

// Sparklingstadt ID's OpenID Connect discovery document, read as genericOAuth reads it (buildProviders and
// fetchDiscovery of better-auth/dist/plugins/generic-oauth/index.mjs) for typle-r's sidProvider
// (src/server/betterAuth.ts: discoveryUrl from AUTH_SID_ISSUER, requireIdTokenVerification).
//
// Better Auth reads it when the instance starts; a provider whose discovery fails is skipped and tried again by the
// next request that names it (retryDiscovery, with a 10 s timeout), and one that loaded is kept for the instance's
// life. The Go backend reads it at the first login instead of at its start, so that it starts whether or not the ID
// server is up, and keeps it for the process's life the same way: a failure is not kept.

// SIDDiscovery is what a login needs of the discovery document. JWKSURI is resolved against the document's URL;
// SigningAlgs is id_token_signing_alg_values_supported (an OpenID provider when not empty).
type SIDDiscovery struct {
	AuthorizationEndpoint, TokenEndpoint, UserInfoEndpoint string
	JWKSURI, Issuer                                        string
	SigningAlgs                                            []string
}

// discoveryTimeout is DISCOVERY_RETRY_TIMEOUT_MS: a request waits on discovery for at most 10 s.
const discoveryTimeout = 10 * time.Second

var discoveries = struct {
	sync.Mutex
	loaded map[string]SIDDiscovery
}{loaded: map[string]SIDDiscovery{}}

// DiscoveryURL is the discovery document of an issuer: `${AUTH_SID_ISSUER without trailing slashes}/.well-known/
// openid-configuration`.
func DiscoveryURL(issuer string) string {
	return strings.TrimRight(issuer, "/") + "/.well-known/openid-configuration"
}

// LoadSIDDiscovery is the discovery document of issuer, fetched with client (http.DefaultClient when nil) the first
// time it loads and then kept. It fails, and is not kept, when genericOAuth would skip the provider: the document
// cannot be fetched (an answer that is not 2xx, or a request over 10 s), is not a JSON object, has an issuer that is
// no URL, or lacks an authorization endpoint, a token endpoint, an issuer or a jwks_uri (typle-r requires verified ID
// tokens).
func LoadSIDDiscovery(ctx context.Context, issuer string, client *http.Client) (SIDDiscovery, error) {
	at := DiscoveryURL(issuer)
	discoveries.Lock()
	found, ok := discoveries.loaded[at]
	discoveries.Unlock()
	if ok {
		return found, nil
	}
	found, err := fetchDiscovery(ctx, at, client)
	if err != nil {
		return SIDDiscovery{}, err
	}
	discoveries.Lock()
	discoveries.loaded[at] = found
	discoveries.Unlock()
	return found, nil
}

// jsonType is better-fetch's JSON_RE: a media type better-fetch parses as JSON (as it does an answer without one).
var jsonType = regexp.MustCompile(`(?i)^application/(?:[\w!#$%&*.^` + "`" + `~-]*\+)?json$`)

func fetchDiscovery(ctx context.Context, at string, client *http.Client) (SIDDiscovery, error) {
	if client == nil {
		client = http.DefaultClient
	}
	ctx, cancel := context.WithTimeout(ctx, discoveryTimeout)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, at, nil)
	if err != nil {
		return SIDDiscovery{}, err
	}
	response, err := client.Do(request)
	if err != nil {
		return SIDDiscovery{}, err
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return SIDDiscovery{}, err
	}
	if response.StatusCode < 200 || response.StatusCode > 299 {
		return SIDDiscovery{}, fmt.Errorf("auth: discovery %s answered %d", at, response.StatusCode)
	}
	if contentType := response.Header.Get("Content-Type"); contentType != "" {
		mediaType, _, _ := strings.Cut(contentType, ";")
		if !jsonType.MatchString(mediaType) {
			return SIDDiscovery{}, fmt.Errorf("auth: discovery %s is %s", at, contentType)
		}
	}
	var document struct {
		Issuer                string `json:"issuer"`
		AuthorizationEndpoint string `json:"authorization_endpoint"`
		TokenEndpoint         string `json:"token_endpoint"`
		UserInfoEndpoint      string `json:"userinfo_endpoint"`
		JWKSURI               string `json:"jwks_uri"`
		SigningAlgs           []any  `json:"id_token_signing_alg_values_supported"`
	}
	if err := json.Unmarshal(body, &document); err != nil {
		return SIDDiscovery{}, fmt.Errorf("auth: discovery %s: %w", at, err)
	}
	if document.Issuer != "" && !absoluteURL(document.Issuer) {
		return SIDDiscovery{}, fmt.Errorf("auth: discovery %s: the issuer %q is no URL", at, document.Issuer)
	}
	if document.AuthorizationEndpoint == "" || document.TokenEndpoint == "" {
		return SIDDiscovery{}, errors.New("auth: discovery left no usable authorization endpoint or token exchange")
	}
	if document.JWKSURI == "" || document.Issuer == "" {
		return SIDDiscovery{}, errors.New("auth: verified ID tokens need an issuer and a jwks_uri in the discovery document")
	}
	base, _ := url.Parse(at)
	jwks, err := base.Parse(document.JWKSURI)
	if err != nil {
		return SIDDiscovery{}, fmt.Errorf("auth: discovery %s: invalid jwks_uri %q", at, document.JWKSURI)
	}
	var algs []string
	for _, alg := range document.SigningAlgs {
		if s, ok := alg.(string); ok {
			algs = append(algs, s)
		}
	}
	return SIDDiscovery{
		AuthorizationEndpoint: document.AuthorizationEndpoint, TokenEndpoint: document.TokenEndpoint,
		UserInfoEndpoint: document.UserInfoEndpoint, JWKSURI: jwks.String(), Issuer: document.Issuer, SigningAlgs: algs,
	}, nil
}

// absoluteURL reports whether new URL(s) would parse: a scheme and what follows it.
func absoluteURL(s string) bool {
	u, err := url.Parse(s)
	return err == nil && u.Scheme != "" && (u.Host != "" || u.Opaque != "" || u.Path != "")
}
