package auth

import "testing"

// githubUser of src/server/authUser.ts, with the profile read as GitHub's /user answers it.
func TestGithubUser(t *testing.T) {
	for body, want := range map[string][3]string{
		`{"id":42,"login":"ann","name":"  Ann Lee ","avatar_url":"https://a/1"}`: {"github:42", "Ann Lee", "https://a/1"},
		`{"id":42,"login":" ann ","name":"   ","avatar_url":"https://a/1"}`:      {"github:42", "ann", "https://a/1"},
		`{"id":42,"login":"ann","name":null,"avatar_url":"https://a/1"}`:         {"github:42", "ann", "https://a/1"},
		`{"id":42,"login":"ann"}`:                   {"github:42", "ann", ""},
		`{"id":"7","login":"ann","avatar_url":"x"}`: {"github:7", "ann", "x"},
	} {
		profile, err := DecodeGithubProfile([]byte(body))
		if err != nil {
			t.Fatalf("%s: %v", body, err)
		}
		id, name, image := GithubUser(profile)
		if id != want[0] || name != want[1] || image != want[2] {
			t.Errorf("%s: GithubUser = %q %q %q, want %q", body, id, name, image, want)
		}
	}
	profile, _ := DecodeGithubProfile([]byte(`{"id":42,"login":"ann"}`))
	if profile.AccountID != "42" || profile.AvatarURL != nil {
		t.Fatalf("profile = %+v", profile)
	}

	// String(profile.id) is the account ID, whatever the id is.
	for body, want := range map[string]string{`{"id":4.2e1,"login":"a"}`: "42", `{"id":true,"login":"a"}`: "true",
		`{"id":{},"login":"a"}`: "[object Object]", `{"id":[1,null,"x"],"login":"a"}`: "1,,x", `{"id":1e21,"login":"a"}`: "1e+21",
		`{"id":1.5e-7,"login":"a"}`: "1.5e-7", `{"id":0.000001,"login":"a"}`: "0.000001"} {
		if profile, err := DecodeGithubProfile([]byte(body)); err != nil || profile.AccountID != want {
			t.Errorf("%s: account ID %q, %v; want %q", body, profile.AccountID, err, want)
		}
	}

	// mapProfileToUser throws where githubUser calls trim on what is no string, as for an answer that is no object: the
	// callback fails (500).
	for _, body := range []string{`{"id":42,"name":5,"login":"ann"}`, `{"id":42,"name":""}`, `{"id":42,"login":7}`, `[]`, `"x"`, `null`} {
		if _, err := DecodeGithubProfile([]byte(body)); err != ErrProfileThrows {
			t.Errorf("%s: err = %v", body, err)
		}
	}
	// A profile without an id gives no account (unable_to_get_user_info).
	for _, body := range []string{`{"login":"ann"}`, `{"id":null,"login":"ann"}`, `{"id":" ","login":"ann"}`} {
		if _, err := DecodeGithubProfile([]byte(body)); err != ErrNoAccountID {
			t.Errorf("%s: err = %v", body, err)
		}
	}
}
