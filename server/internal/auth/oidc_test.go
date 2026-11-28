package auth

import (
	"context"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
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
