package auth

import "testing"

func TestCodeChallengeIsS256(t *testing.T) {
	// RFC 7636, appendix B.
	if got := CodeChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"); got != "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM" {
		t.Fatalf("challenge = %q", got)
	}
}

// createAuthorizationURL's query: its parameters in its order, as URLSearchParams writes them, after the endpoint's own
// query less the names it sets.
func TestAuthorizationURLIsWhatCreateAuthorizationURLBuilds(t *testing.T) {
	got, err := AuthorizationURL(AuthorizationRequest{
		Endpoint: "https://github.com/login/oauth/authorize", ClientID: "client id", State: "st",
		RedirectURI: "http://localhost:3000/api/auth/callback/github", CodeVerifier: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk",
	})
	want := "https://github.com/login/oauth/authorize?response_type=code&client_id=client+id&state=st" +
		"&redirect_uri=http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fgithub" +
		"&code_challenge_method=S256&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
	if err != nil || got != want {
		t.Fatalf("url = %s, %v\nwant  %s", got, err, want)
	}

	got, err = AuthorizationURL(AuthorizationRequest{
		Endpoint: "https://id.example/authorize?tenant=a%20b&&state=old&x=1", ClientID: "c", State: "st",
		Scopes: []string{"openid", "email", "profile"}, RedirectURI: "http://localhost:3000/api/auth/callback/sid",
		LoginHint: "a@b", Nonce: "n", CodeVerifier: "v",
		AdditionalParams: []Param{{"x", "2"}, {"state", "ignored"}, {"login_hint", "replaced"}, {"prompt", "login"}, {"star", "*~"}},
	})
	want = "https://id.example/authorize?tenant=a%20b&&response_type=code&client_id=c&state=st&scope=openid+email+profile" +
		"&redirect_uri=http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fsid&login_hint=replaced&nonce=n" +
		"&code_challenge_method=S256&code_challenge=" + CodeChallenge("v") + "&x=2&prompt=login&star=*%7E"
	if err != nil || got != want {
		t.Fatalf("url = %s, %v\nwant  %s", got, err, want)
	}

	if _, err := AuthorizationURL(AuthorizationRequest{Endpoint: "not a url", ClientID: "c"}); err == nil {
		t.Fatal("a relative endpoint made a URL")
	}
}
