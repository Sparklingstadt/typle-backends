package auth

import (
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/url"
	"regexp"
	"slices"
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

// Sparklingstadt ID's ID tokens are checked as genericOAuth checks them (getUserInfo → verifyProviderIdToken →
// verifyIdToken of @better-auth/core/dist/oauth2/verify-id-token.mjs, which is jose's jwtVerify against
// createRemoteJWKSet of the discovery's jwks_uri). Only ES256 and RS256 are read: the algorithms an ID server of
// Sparklingstadt signs with, written out with the standard library so that what is checked can be read here.

// JWK is a member of a JSON Web Key Set, as jose reads it to pick a key: its fields, "" (or nil) when absent.
type JWK struct {
	Kty, Kid, Alg, Use, Crv, X, Y, N, E string
	// KeyOps is key_ops; KeyOpsSet whether it was there. Ext is ext, which must be a boolean when there.
	KeyOps    []string
	KeyOpsSet bool
	BadField  bool // a field of the wrong type, which makes jose skip the key
	HasKid    bool
	HasAlg    bool
	HasUse    bool
}

// JWKS is a JSON Web Key Set.
type JWKS struct{ Keys []JWK }

// ParseJWKS reads a key set as jose does (isJwkSet): an object whose keys is an array of objects.
func ParseJWKS(data []byte) (JWKS, error) {
	value, ok := decodeJSValue(data)
	set, isObject := value.(map[string]any)
	if !ok || !isObject {
		return JWKS{}, errors.New("auth: the JSON Web Key Set is not an object")
	}
	list, isList := set["keys"].([]any)
	if !isList {
		return JWKS{}, errors.New("auth: the JSON Web Key Set has no keys")
	}
	var out JWKS
	for _, item := range list {
		fields, isObject := item.(map[string]any)
		if !isObject {
			return JWKS{}, errors.New("auth: a member of the JSON Web Key Set is not an object")
		}
		var key JWK
		text := func(name string, to *string) bool {
			value, present := fields[name]
			if !present {
				return false
			}
			s, isText := value.(string)
			if !isText {
				key.BadField = true
			}
			*to = s
			return true
		}
		text("kty", &key.Kty)
		key.HasKid = text("kid", &key.Kid)
		key.HasAlg = text("alg", &key.Alg)
		key.HasUse = text("use", &key.Use)
		text("crv", &key.Crv)
		text("x", &key.X)
		text("y", &key.Y)
		text("n", &key.N)
		text("e", &key.E)
		if ext, present := fields["ext"]; present {
			if _, isBool := ext.(bool); !isBool {
				key.BadField = true
			}
		}
		if ops, present := fields["key_ops"]; present {
			key.KeyOpsSet = true
			list, isList := ops.([]any)
			seen := map[string]bool{}
			for _, op := range list {
				s, isText := op.(string)
				if !isText || seen[s] {
					key.BadField = true
				}
				seen[s] = true
				key.KeyOps = append(key.KeyOps, s)
			}
			if !isList {
				key.BadField = true
			}
		}
		out.Keys = append(out.Keys, key)
	}
	return out, nil
}

// idTokenTolerance is ID_TOKEN_CLOCK_TOLERANCE_SECONDS: exp, nbf and iat may be 30 s off.
const idTokenTolerance = 30

// idTokenRequiredClaims is ID_TOKEN_REQUIRED_CLAIMS.
var idTokenRequiredClaims = []string{"iss", "sub", "aud", "exp", "iat"}

// errNoMatchingKey is jose's JWKSNoMatchingKey: no key of the set can check the token, for which a remote set is
// fetched again.
var errNoMatchingKey = errors.New("auth: no key of the JSON Web Key Set matches the ID token")

// idTokenAlgs are the algorithms read here, with the key type and curve each needs (jose's JWS table).
var idTokenAlgs = map[string]struct{ kty, crv string }{"ES256": {"EC", "P-256"}, "RS256": {"RSA", ""}}

// VerifyIDToken is verifyIdToken: the token's claims when it is a JWS of ES256 or RS256 (and of algorithms, when given:
// the discovery's id_token_signing_alg_values_supported) signed by the one key of keys it can name, issued by issuer for
// audience, with iss, sub, aud, exp and iat, exp not passed and nbf reached (30 s of tolerance either way), and, when
// nonce is not empty, that nonce. Claims are JSON as JSON.parse reads it (numbers float64).
func VerifyIDToken(token string, keys JWKS, issuer, audience, nonce string, now time.Time, algorithms ...string) (map[string]any, error) {
	if audience == "" {
		return nil, errors.New("auth: ID token audience is not configured")
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return nil, errors.New("auth: the ID token is not a compact JWS")
	}
	headerJSON, err := base64.RawURLEncoding.DecodeString(parts[0])
	if err != nil {
		return nil, errors.New("auth: the ID token's header is not base64url")
	}
	var header map[string]any
	if err := json.Unmarshal(headerJSON, &header); err != nil || header == nil {
		return nil, errors.New("auth: the ID token's header is not a JSON object")
	}
	if _, critical := header["crit"]; critical {
		return nil, errors.New("auth: the ID token has critical header parameters")
	}
	alg, _ := header["alg"].(string)
	entry, known := idTokenAlgs[alg]
	if !known || len(algorithms) > 0 && !slices.Contains(algorithms, alg) {
		return nil, fmt.Errorf("auth: the ID token's alg %q is not allowed", alg)
	}
	kidValue, hasKid := header["kid"]
	kid, kidIsText := kidValue.(string)

	// The key: createLocalJWKSet's isUsableJWK, which must leave exactly one.
	var candidates []JWK
	for _, key := range keys.Keys {
		usable := !key.BadField && (!key.KeyOpsSet || slices.Contains(key.KeyOps, "verify")) && key.Kty == entry.kty &&
			(!hasKid || kidIsText && key.HasKid && key.Kid == kid) && (!key.HasAlg || key.Alg == alg) &&
			(!key.HasUse || key.Use == "sig") && (entry.crv == "" || key.Crv == entry.crv)
		if usable {
			candidates = append(candidates, key)
		}
	}
	switch len(candidates) {
	case 0:
		return nil, errNoMatchingKey
	case 1:
	default:
		return nil, errors.New("auth: several keys of the JSON Web Key Set match the ID token")
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return nil, errors.New("auth: the ID token's signature is not base64url")
	}
	sum := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if err := verifySignature(candidates[0], alg, sum[:], signature); err != nil {
		return nil, err
	}

	payloadJSON, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return nil, errors.New("auth: the ID token's payload is not base64url")
	}
	var claims map[string]any
	if err := json.Unmarshal(payloadJSON, &claims); err != nil || claims == nil {
		return nil, errors.New("auth: the ID token's payload is not a JSON object")
	}
	for _, name := range idTokenRequiredClaims {
		if _, present := claims[name]; !present {
			return nil, fmt.Errorf("auth: the ID token has no %s", name)
		}
	}
	if claims["iss"] != issuer {
		return nil, errors.New("auth: the ID token's iss is not the issuer")
	}
	switch aud := claims["aud"].(type) {
	case string:
		if aud != audience {
			return nil, errors.New("auth: the ID token is not for this client")
		}
	case []any:
		if !slices.Contains(aud, any(audience)) {
			return nil, errors.New("auth: the ID token is not for this client")
		}
	default:
		return nil, errors.New("auth: the ID token's aud is not a string or a list")
	}
	seconds := float64(now.Unix())
	if _, isNumber := claims["iat"].(float64); !isNumber {
		return nil, errors.New("auth: the ID token's iat is not a number")
	}
	if nbf, present := claims["nbf"]; present {
		at, isNumber := nbf.(float64)
		if !isNumber || at > seconds+idTokenTolerance {
			return nil, errors.New("auth: the ID token is not yet valid")
		}
	}
	exp, isNumber := claims["exp"].(float64)
	if !isNumber || exp <= seconds-idTokenTolerance {
		return nil, errors.New("auth: the ID token has expired")
	}
	if nonce != "" && claims["nonce"] != nonce {
		return nil, errors.New("auth: the ID token's nonce does not match")
	}
	return claims, nil
}

// verifySignature checks an ES256 (r and s of 32 bytes each) or RS256 (PKCS #1 v1.5, a key of 2048 bits or more)
// signature of digest, the SHA-256 of the signing input.
func verifySignature(key JWK, alg string, digest, signature []byte) error {
	decode := func(s string) []byte {
		b, err := base64.RawURLEncoding.DecodeString(s)
		if err != nil {
			return nil
		}
		return b
	}
	switch alg {
	case "ES256":
		x, y := decode(key.X), decode(key.Y)
		if len(x) != 32 || len(y) != 32 {
			return errors.New("auth: the EC key is not of P-256")
		}
		public, err := ecdsa.ParseUncompressedPublicKey(elliptic.P256(), append(append([]byte{4}, x...), y...))
		if err != nil {
			return err
		}
		if len(signature) != 64 ||
			!ecdsa.Verify(public, digest, new(big.Int).SetBytes(signature[:32]), new(big.Int).SetBytes(signature[32:])) {
			return errors.New("auth: the ID token's signature does not check out")
		}
		return nil
	case "RS256":
		n, e := decode(key.N), decode(key.E)
		if len(n) == 0 || len(e) == 0 || len(e) > 4 {
			return errors.New("auth: the RSA key is malformed")
		}
		public := &rsa.PublicKey{N: new(big.Int).SetBytes(n), E: int(new(big.Int).SetBytes(e).Int64())}
		if public.N.BitLen() < 2048 {
			return errors.New("auth: RS256 requires a key of 2048 bits or more")
		}
		if err := rsa.VerifyPKCS1v15(public, crypto.SHA256, digest, signature); err != nil {
			return errors.New("auth: the ID token's signature does not check out")
		}
		return nil
	}
	return fmt.Errorf("auth: alg %q is not read", alg)
}

// The remote key sets, as createRemoteJWKSet keeps one per provider for the instance's life: fetched when first needed
// and again once 10 minutes old, and, for a token that names a key the set lacks, once more if the last fetch is 30 s
// old.
const (
	jwksCacheMaxAge = 10 * time.Minute
	jwksCooldown    = 30 * time.Second
	jwksTimeout     = 5 * time.Second
)

type remoteKeySet struct {
	keys      JWKS
	fetchedAt time.Time
}

var remoteKeys = struct {
	sync.Mutex
	sets map[string]*remoteKeySet
}{sets: map[string]*remoteKeySet{}}

// fetchJWKS is jose's fetchJwks: a GET of the key set (Accept: application/json, application/jwk-set+json) that must be
// answered 200, without following a redirect, within 5 s, with a key set.
func fetchJWKS(ctx context.Context, client *http.Client, at string) (JWKS, error) {
	ctx, cancel := context.WithTimeout(ctx, jwksTimeout)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, at, nil)
	if err != nil {
		return JWKS{}, err
	}
	request.Header.Set("Accept", "application/json, application/jwk-set+json")
	request.Header.Set("User-Agent", "jose/v6.2.18")
	c := *httpClient(client)
	c.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	response, err := c.Do(request)
	if err != nil {
		return JWKS{}, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return JWKS{}, errors.New("auth: expected 200 OK from the JSON Web Key Set HTTP response")
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return JWKS{}, err
	}
	return ParseJWKS(body)
}

func loadRemoteKeys(ctx context.Context, client *http.Client, at string) (JWKS, error) {
	keys, err := fetchJWKS(ctx, client, at)
	if err != nil {
		return JWKS{}, err
	}
	remoteKeys.Lock()
	remoteKeys.sets[at] = &remoteKeySet{keys: keys, fetchedAt: time.Now()}
	remoteKeys.Unlock()
	return keys, nil
}

// VerifyRemoteIDToken is VerifyIDToken with the key set of jwksURI, kept as createRemoteJWKSet keeps it. A key set that
// cannot be fetched fails the token, as verifyProviderIdToken turns every error into false.
func VerifyRemoteIDToken(ctx context.Context, client *http.Client, jwksURI, token, issuer, audience, nonce string, now time.Time,
	algorithms []string) (map[string]any, error) {
	remoteKeys.Lock()
	set := remoteKeys.sets[jwksURI]
	remoteKeys.Unlock()
	var keys JWKS
	if set == nil || time.Since(set.fetchedAt) >= jwksCacheMaxAge {
		var err error
		if keys, err = loadRemoteKeys(ctx, client, jwksURI); err != nil {
			return nil, err
		}
		set = &remoteKeySet{keys: keys, fetchedAt: time.Now()}
	}
	claims, err := VerifyIDToken(token, set.keys, issuer, audience, nonce, now, algorithms...)
	if errors.Is(err, errNoMatchingKey) && time.Since(set.fetchedAt) >= jwksCooldown {
		if keys, err = loadRemoteKeys(ctx, client, jwksURI); err != nil {
			return nil, err
		}
		return VerifyIDToken(token, keys, issuer, audience, nonce, now, algorithms...)
	}
	return claims, err
}
