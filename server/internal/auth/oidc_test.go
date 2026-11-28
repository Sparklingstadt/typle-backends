package auth

import (
	"context"
	"crypto/ecdsa"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// discoveryServer serves an OpenID Connect discovery document at /issuer/.well-known/openid-configuration; while
// broken it answers 500. It counts the requests.
func discoveryServer(t *testing.T, document func(base string) string) (*httptest.Server, *atomic.Bool, *atomic.Int32) {
	t.Helper()
	var broken atomic.Bool
	var hits atomic.Int32
	var server *httptest.Server
	server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		if r.URL.Path != "/issuer/.well-known/openid-configuration" || broken.Load() {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(document(server.URL)))
	}))
	t.Cleanup(server.Close)
	return server, &broken, &hits
}

func TestSIDDiscoveryIsReadOnceItLoads(t *testing.T) {
	server, broken, hits := discoveryServer(t, func(base string) string {
		return `{"issuer":"` + base + `/issuer","authorization_endpoint":"` + base + `/authorize","token_endpoint":"` + base +
			`/token","userinfo_endpoint":"` + base + `/userinfo","jwks_uri":"../jwks","id_token_signing_alg_values_supported":["RS256"]}`
	})
	ctx := context.Background()

	// A provider that cannot be reached is not kept: the next login asks again.
	broken.Store(true)
	if _, err := LoadSIDDiscovery(ctx, server.URL+"/issuer/", server.Client()); err == nil {
		t.Fatal("a failed discovery loaded")
	}
	broken.Store(false)
	got, err := LoadSIDDiscovery(ctx, server.URL+"/issuer//", server.Client())
	if err != nil {
		t.Fatal(err)
	}
	want := SIDDiscovery{
		AuthorizationEndpoint: server.URL + "/authorize", TokenEndpoint: server.URL + "/token", UserInfoEndpoint: server.URL + "/userinfo",
		// jwks_uri is read against the discovery document's URL.
		JWKSURI: server.URL + "/issuer/jwks", Issuer: server.URL + "/issuer", SigningAlgs: []string{"RS256"},
	}
	if got.AuthorizationEndpoint != want.AuthorizationEndpoint || got.TokenEndpoint != want.TokenEndpoint ||
		got.UserInfoEndpoint != want.UserInfoEndpoint || got.JWKSURI != want.JWKSURI || got.Issuer != want.Issuer ||
		len(got.SigningAlgs) != 1 || got.SigningAlgs[0] != "RS256" {
		t.Fatalf("discovery = %+v\nwant        %+v", got, want)
	}
	before := hits.Load()
	broken.Store(true)
	if again, err := LoadSIDDiscovery(ctx, server.URL+"/issuer", server.Client()); err != nil || again.Issuer != want.Issuer {
		t.Fatalf("cached discovery = %+v, %v", again, err)
	}
	if hits.Load() != before {
		t.Fatal("a loaded discovery was fetched again")
	}
}

// genericOAuth skips the provider when discovery leaves it without an authorization or token endpoint, or, as typle-r
// requires verified ID tokens, without an issuer and jwks_uri.
func TestSIDDiscoveryMustHaveWhatTheLoginNeeds(t *testing.T) {
	for name, document := range map[string]string{
		"not json":         `<html>`,
		"no authorization": `{"issuer":"https://id.example","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}`,
		"no token":         `{"issuer":"https://id.example","authorization_endpoint":"https://id.example/a","jwks_uri":"https://id.example/k"}`,
		"no jwks":          `{"issuer":"https://id.example","authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t"}`,
		"no issuer":        `{"authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}`,
		"issuer no url":    `{"issuer":"id.example","authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}`,
	} {
		server, _, _ := discoveryServer(t, func(string) string { return document })
		if got, err := LoadSIDDiscovery(context.Background(), server.URL+"/issuer", server.Client()); err == nil {
			t.Errorf("%s: loaded %+v", name, got)
		}
	}
}

// ID tokens are checked as genericOAuth checks Sparklingstadt ID's (verifyIdToken of @better-auth/core/dist/oauth2 with
// jose's jwtVerify and a remote key set): the signature by the one key of the set the token can name, the issuer, the
// audience, the required claims (iss, sub, aud, exp, iat), exp and nbf with 30 s of tolerance, and the nonce.
func TestVerifyIDToken(t *testing.T) {
	now := time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)
	ec, rsaKey, other := newECKey(t), newRSAKey(t), newECKey(t)
	keys := jwksOf(t, jwkOf(ec, "e"), jwkOf(rsaKey, "r"))
	claims := func(change map[string]any) map[string]any {
		c := map[string]any{"iss": "https://id.example", "sub": "abc", "aud": "client", "iat": now.Unix(), "exp": now.Unix() + 300, "nonce": "n",
			"email_verified": true}
		for k, v := range change {
			if v == nil {
				delete(c, k)
			} else {
				c[k] = v
			}
		}
		return c
	}
	verify := func(token string, keys JWKS, algs ...string) error {
		_, err := VerifyIDToken(token, keys, "https://id.example", "client", "n", now, algs...)
		return err
	}

	got, err := VerifyIDToken(signJWT(t, ec, map[string]any{"alg": "ES256", "kid": "e"}, claims(nil)), keys, "https://id.example", "client", "n", now, "ES256")
	if err != nil || got["sub"] != "abc" || got["email_verified"] != true {
		t.Fatalf("ES256: %v, %v", got, err)
	}
	if err := verify(signJWT(t, rsaKey, map[string]any{"alg": "RS256", "kid": "r"}, claims(nil)), keys); err != nil {
		t.Fatalf("RS256: %v", err)
	}
	// A token without a kid is checked with the one key of its type; a key without a kid serves only such a token.
	if err := verify(signJWT(t, rsaKey, map[string]any{"alg": "RS256"}, claims(nil)), keys); err != nil {
		t.Fatalf("no kid: %v", err)
	}
	if err := verify(signJWT(t, ec, map[string]any{"alg": "ES256"}, claims(nil)), jwksOf(t, jwkOf(ec, ""))); err != nil {
		t.Fatalf("key without a kid: %v", err)
	}
	// An audience among several, and an exp within the tolerance, pass.
	if err := verify(signJWT(t, ec, map[string]any{"alg": "ES256", "kid": "e"}, claims(map[string]any{"aud": []string{"x", "client"},
		"exp": now.Unix() - 20})), keys); err != nil {
		t.Fatalf("aud list: %v", err)
	}
	// No nonce expected: none is checked.
	if _, err := VerifyIDToken(signJWT(t, ec, map[string]any{"alg": "ES256", "kid": "e"}, claims(map[string]any{"nonce": nil})), keys,
		"https://id.example", "client", "", now); err != nil {
		t.Fatalf("no nonce: %v", err)
	}

	es := func(header map[string]any, c map[string]any) string { return signJWT(t, ec, header, c) }
	kid := map[string]any{"alg": "ES256", "kid": "e"}
	for name, c := range map[string]struct {
		token string
		keys  JWKS
		algs  []string
	}{
		"another key":            {signJWT(t, other, kid, claims(nil)), keys, nil},
		"kid of no key":          {es(map[string]any{"alg": "ES256", "kid": "z"}, claims(nil)), keys, nil},
		"kid, key without kid":   {es(kid, claims(nil)), jwksOf(t, jwkOf(ec, "")), nil},
		"two keys, no kid":       {es(map[string]any{"alg": "ES256"}, claims(nil)), jwksOf(t, jwkOf(ec, ""), jwkOf(other, "o")), nil},
		"key of another alg":     {es(kid, claims(nil)), jwksOf(t, map[string]any{"kty": "EC", "crv": "P-256", "kid": "e", "alg": "ES384", "x": jwkOf(ec, "")["x"], "y": jwkOf(ec, "")["y"]}), nil},
		"key for encryption":     {es(kid, claims(nil)), jwksOf(t, map[string]any{"kty": "EC", "crv": "P-256", "kid": "e", "use": "enc", "x": jwkOf(ec, "")["x"], "y": jwkOf(ec, "")["y"]}), nil},
		"alg not offered":        {es(kid, claims(nil)), keys, []string{"RS256"}},
		"alg none":               {es(map[string]any{"alg": "none", "kid": "e"}, claims(nil)), keys, nil},
		"alg HS256":              {es(map[string]any{"alg": "HS256", "kid": "e"}, claims(nil)), keys, nil},
		"crit":                   {es(map[string]any{"alg": "ES256", "kid": "e", "crit": []string{"exp"}}, claims(nil)), keys, nil},
		"another iss":            {es(kid, claims(map[string]any{"iss": "https://evil.example"})), keys, nil},
		"another aud":            {es(kid, claims(map[string]any{"aud": "other"})), keys, nil},
		"exp past":               {es(kid, claims(map[string]any{"exp": now.Unix() - 30})), keys, nil},
		"exp not a number":       {es(kid, claims(map[string]any{"exp": "soon"})), keys, nil},
		"nbf ahead":              {es(kid, claims(map[string]any{"nbf": now.Unix() + 31})), keys, nil},
		"another nonce":          {es(kid, claims(map[string]any{"nonce": "m"})), keys, nil},
		"no nonce":               {es(kid, claims(map[string]any{"nonce": nil})), keys, nil},
		"no sub":                 {es(kid, claims(map[string]any{"sub": nil})), keys, nil},
		"no iat":                 {es(kid, claims(map[string]any{"iat": nil})), keys, nil},
		"no exp":                 {es(kid, claims(map[string]any{"exp": nil})), keys, nil},
		"iat not a number":       {es(kid, claims(map[string]any{"iat": "now"})), keys, nil},
		"not a JWT":              {"a.b", keys, nil},
		"payload no JSON object": {strings.Join(strings.Split(es(kid, claims(nil)), ".")[:1], "") + "." + b64([]byte("[1]")) + ".x", keys, nil},
	} {
		if err := verify(c.token, c.keys, c.algs...); err == nil {
			t.Errorf("%s: verified", name)
		}
	}
	// A signature that is not of the token: change one character of the payload.
	token := es(kid, claims(nil))
	parts := strings.Split(token, ".")
	parts[1] = b64([]byte(`{"iss":"https://id.example","sub":"xyz","aud":"client","iat":1,"exp":9999999999,"nonce":"n"}`))
	if err := verify(strings.Join(parts, "."), keys); err == nil {
		t.Error("a payload of another signature verified")
	}
}

// The key set is fetched from the ID server and kept 10 minutes; a token naming a key it lacks fetches it again, at most
// once in 30 s (jose's createRemoteJWKSet).
func TestRemoteKeysAreFetchedAgainForANewKey(t *testing.T) {
	now := time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)
	first, second := newECKey(t), newECKey(t)
	var served atomic.Value
	served.Store([]map[string]any{jwkOf(first, "1")})
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": served.Load()})
	}))
	t.Cleanup(server.Close)
	claims := map[string]any{"iss": "https://id.example", "sub": "abc", "aud": "client", "iat": now.Unix(), "exp": now.Unix() + 300}
	ctx := context.Background()
	verify := func(key *ecdsa.PrivateKey, kid string) error {
		_, err := VerifyRemoteIDToken(ctx, server.Client(), server.URL+"/jwks", signJWT(t, key, map[string]any{"alg": "ES256", "kid": kid}, claims),
			"https://id.example", "client", "", now, nil)
		return err
	}
	if err := verify(first, "1"); err != nil || hits.Load() != 1 {
		t.Fatalf("first: %v, %d fetches", err, hits.Load())
	}
	if err := verify(first, "1"); err != nil || hits.Load() != 1 {
		t.Fatalf("again: %v, %d fetches", err, hits.Load())
	}
	// A new key within 30 s of the fetch is not fetched.
	served.Store([]map[string]any{jwkOf(first, "1"), jwkOf(second, "2")})
	if err := verify(second, "2"); err == nil || hits.Load() != 1 {
		t.Fatalf("new key in the cooldown: %v, %d fetches", err, hits.Load())
	}
	remoteKeys.Lock()
	remoteKeys.sets[server.URL+"/jwks"].fetchedAt = time.Now().Add(-31 * time.Second)
	remoteKeys.Unlock()
	if err := verify(second, "2"); err != nil || hits.Load() != 2 {
		t.Fatalf("new key after the cooldown: %v, %d fetches", err, hits.Load())
	}
}
