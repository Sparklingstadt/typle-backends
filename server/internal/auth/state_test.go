package auth

import (
	"encoding/json"
	"regexp"
	"testing"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/session"
)

// generateRandomString's alphabet (a-z, 0-9, A-Z, - and _).
var randomText = regexp.MustCompile(`^[a-zA-Z0-9_-]+$`)

func TestNewStateIsWhatGenerateStateMakes(t *testing.T) {
	now := time.UnixMilli(1_790_000_000_123)
	state, data := NewState(StateRequest{CallbackURL: "/play", ErrorURL: "/signin"}, now)
	if len(state) != 32 || !randomText.MatchString(state) {
		t.Fatalf("state = %q", state)
	}
	if len(data.CodeVerifier) != 128 || !randomText.MatchString(data.CodeVerifier) {
		t.Fatalf("codeVerifier = %q", data.CodeVerifier)
	}
	if data.CallbackURL != "/play" || data.ErrorURL != "/signin" || data.OAuthState != state || data.IDTokenNonce != "" ||
		data.ExpiresAt != now.UnixMilli()+600_000 {
		t.Fatalf("data = %+v", data)
	}
	other, _ := NewState(StateRequest{CallbackURL: "/play"}, now)
	if other == state {
		t.Fatal("two states are the same")
	}

	// A provider that binds its ID token to the login (Sparklingstadt ID) gets a nonce of 32 characters.
	_, withNonce := NewState(StateRequest{CallbackURL: "/play", Nonce: true}, now)
	if len(withNonce.IDTokenNonce) != 32 || !randomText.MatchString(withNonce.IDTokenNonce) {
		t.Fatalf("nonce = %q", withNonce.IDTokenNonce)
	}
}

// The verification row's value is JSON.stringify({...stateData, oauthState}): the keys in generateState's order, the
// fields that are undefined left out.
func TestStateValueIsWrittenAsBetterAuthWritesIt(t *testing.T) {
	data := StateData{CallbackURL: "/play", CodeVerifier: "v", ErrorURL: "/signin", ExpiresAt: 1700000600000, IDTokenNonce: "n", OAuthState: "s"}
	got, err := json.Marshal(data)
	if err != nil {
		t.Fatal(err)
	}
	if want := `{"callbackURL":"/play","codeVerifier":"v","errorURL":"/signin","expiresAt":1700000600000,"idTokenNonce":"n","oauthState":"s"}`; string(got) != want {
		t.Fatalf("value = %s\nwant    %s", got, want)
	}

	yes := true
	data = StateData{CallbackURL: "http://localhost:3000", CodeVerifier: "v", NewUserURL: "/new", RequestSignUp: &yes, ExpiresAt: 1, OAuthState: "s"}
	got, _ = json.Marshal(data)
	if want := `{"callbackURL":"http://localhost:3000","codeVerifier":"v","newUserURL":"/new","expiresAt":1,"requestSignUp":true,"oauthState":"s"}`; string(got) != want {
		t.Fatalf("value = %s\nwant    %s", got, want)
	}

	// additionalData comes first ({...additionalData, callbackURL, ...}): a key of the state keeps its place with the
	// state's value, and one the state leaves undefined is dropped.
	data = StateData{CallbackURL: "/play", CodeVerifier: "v", ExpiresAt: 1, OAuthState: "s", Extra: []Param{
		{"foo", `1`}, {"callbackURL", `"https://evil.example"`}, {"errorURL", `"https://evil.example"`}, {"bar", `{"a":[1]}`},
	}}
	got, _ = json.Marshal(data)
	if want := `{"foo":1,"callbackURL":"/play","bar":{"a":[1]},"codeVerifier":"v","expiresAt":1,"oauthState":"s"}`; string(got) != want {
		t.Fatalf("value = %s\nwant    %s", got, want)
	}

	var read StateData
	if err := json.Unmarshal(got, &read); err != nil || read.CallbackURL != "/play" || read.CodeVerifier != "v" || read.OAuthState != "s" || read.ExpiresAt != 1 {
		t.Fatalf("read = %+v, %v", read, err)
	}
}

func TestStateIdentifierAndCookie(t *testing.T) {
	if got := StateIdentifier("abc"); got != "auth-state:abc" {
		t.Fatalf("identifier = %q", got)
	}
	if got := session.SetCookie(StateCookie(false), "v"); got != "better-auth.state=v; Max-Age=300; Path=/; HttpOnly; SameSite=Lax" {
		t.Fatalf("cookie = %q", got)
	}
	if got := session.SetCookie(StateCookie(true), "v"); got != "__Secure-better-auth.state=v; Max-Age=300; Path=/; HttpOnly; Secure; SameSite=Lax" {
		t.Fatalf("secure cookie = %q", got)
	}
}
