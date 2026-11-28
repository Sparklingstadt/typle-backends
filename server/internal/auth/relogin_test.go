package auth

import "testing"

func TestReloginCookies(t *testing.T) {
	for _, c := range []struct {
		secure      bool
		set, expire string
	}{
		{false, "typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax", "typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"},
		{true, "typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; Secure; SameSite=Lax", "typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax"},
	} {
		if got := ReloginSetCookie(c.secure); got != c.set {
			t.Errorf("ReloginSetCookie(%v) = %q", c.secure, got)
		}
		if got := ReloginExpire(c.secure); got != c.expire {
			t.Errorf("ReloginExpire(%v) = %q", c.secure, got)
		}
	}
}
