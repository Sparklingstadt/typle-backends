package auth

import "testing"

// sidUser of src/server/sidLogin.ts.
func TestSidUser(t *testing.T) {
	for _, c := range []struct {
		claims   map[string]any
		id, name string
	}{
		{map[string]any{"sub": "abc", "email_verified": true, "name": " Ann ", "email": "a@x"}, "sid:abc", "Ann"},
		{map[string]any{"sub": "abc", "email_verified": true, "name": " ", "email": "ann@example.test"}, "sid:abc", "ann"},
		{map[string]any{"sub": "abc", "email_verified": true, "name": 5}, "sid:abc", ""},
		{map[string]any{"sub": "a1", "email_verified": true}, "sid:a1", ""},
	} {
		id, name, err := SidUser(c.claims)
		if err != nil || id != c.id || name != c.name {
			t.Errorf("%v: SidUser = %q %q %v", c.claims, id, name, err)
		}
	}
	for _, claims := range []map[string]any{
		{"sub": "abc", "email_verified": false},
		{"sub": "abc", "email_verified": "true"},
		{"sub": "abc"},
		{"sub": "ABC", "email_verified": true},
		{"sub": "a-b", "email_verified": true},
		{"sub": "", "email_verified": true},
		{"sub": 5.0, "email_verified": true},
		{"email_verified": true},
	} {
		if id, _, err := SidUser(claims); err == nil {
			t.Errorf("%v: SidUser = %q", claims, id)
		}
	}
}
