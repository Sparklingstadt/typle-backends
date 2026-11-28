package auth

import (
	"errors"
	"testing"
)

// The verification row's value read back as stateDataSchema of better-auth/dist/state.mjs reads it, and checked against
// the state of the callback.
func TestParseStateData(t *testing.T) {
	data, err := ParseStateData(`{"from":"menu","callbackURL":"/play","codeVerifier":"v","errorURL":"/signin","newUserURL":"/new",`+
		`"expiresAt":1764331200000.5,"requestSignUp":true,"idTokenNonce":"n","oauthState":"s"}`, "s")
	if err != nil || data.CallbackURL != "/play" || data.CodeVerifier != "v" || data.ErrorURL != "/signin" || data.NewUserURL != "/new" ||
		data.ExpiresAt != 1764331200000 || data.RequestSignUp == nil || !*data.RequestSignUp || data.IDTokenNonce != "n" || data.OAuthState != "s" {
		t.Fatalf("ParseStateData = %+v, %v", data, err)
	}
	// Without an oauthState the state is not compared.
	if _, err := ParseStateData(`{"callbackURL":"/","codeVerifier":"v","expiresAt":1}`, "s"); err != nil {
		t.Fatal(err)
	}
	// Another state: state_security_mismatch, with the data (its errorURL) read.
	data, err = ParseStateData(`{"callbackURL":"/","codeVerifier":"v","errorURL":"/e","expiresAt":1,"oauthState":"t"}`, "s")
	if !errors.Is(err, ErrStateSecurityMismatch) || data.ErrorURL != "/e" {
		t.Fatalf("another state = %+v, %v", data, err)
	}
	for _, value := range []string{
		`not json`, `[]`, `null`,
		`{"codeVerifier":"v","expiresAt":1}`,
		`{"callbackURL":"/","expiresAt":1}`,
		`{"callbackURL":"/","codeVerifier":"v"}`,
		`{"callbackURL":"/","codeVerifier":"v","expiresAt":"1"}`,
		`{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"errorURL":null}`,
		`{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"requestSignUp":"yes"}`,
		`{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"idTokenNonce":5}`,
		`{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"oauthState":5}`,
		`{"callbackURL":5,"codeVerifier":"v","expiresAt":1}`,
	} {
		if _, err := ParseStateData(value, "s"); err == nil || errors.Is(err, ErrStateSecurityMismatch) {
			t.Errorf("%s: err = %v", value, err)
		}
	}
}

// appendQueryParams of @better-auth/core/utils/url, as redirectOnError adds ?error= to the error page's URL.
func TestAppendQueryParams(t *testing.T) {
	for input, want := range map[string]string{
		"/signin":                        "/signin?error=state_mismatch",
		"/signin?from=menu":              "/signin?from=menu&error=state_mismatch",
		"/signin?from=menu&":             "/signin?from=menu&error=state_mismatch",
		"http://localhost:3000/signin":   "http://localhost:3000/signin?error=state_mismatch",
		"http://localhost:3000":          "http://localhost:3000/?error=state_mismatch",
		"http://LOCALHOST:3000/a/../b#x": "http://localhost:3000/b?error=state_mismatch#x",
		"/a/./b/../c":                    "/a/c?error=state_mismatch",
	} {
		got, err := AppendQueryParams(input, []Param{{"error", "state_mismatch"}})
		if err != nil || got != want {
			t.Errorf("%s: %q, %v; want %q", input, got, err, want)
		}
	}
	got, _ := AppendQueryParams("/signin", []Param{{"error", "access_denied"}, {"error_description", "The user said no & left"}})
	if got != "/signin?error=access_denied&error_description=The+user+said+no+%26+left" {
		t.Fatalf("with a description: %q", got)
	}
	for _, input := range []string{"//evil.example", "/\\evil.example", "not a url"} {
		if got, err := AppendQueryParams(input, []Param{{"error", "x"}}); err == nil {
			t.Errorf("%s: %q", input, got)
		}
	}
}
