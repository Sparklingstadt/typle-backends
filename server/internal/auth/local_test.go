package auth

import "testing"

func TestAccountsOfTheMadeUpLogins(t *testing.T) {
	if LocalUser != (User{ID: "github:0", Name: "ローカル練習用", Image: ""}) {
		t.Fatalf("LocalUser = %+v", LocalUser)
	}
	if DemoUser != (User{ID: "demo:shared", Name: "デモアカウント", Image: ""}) {
		t.Fatalf("DemoUser = %+v", DemoUser)
	}
	if AccountEmail("github:0") != "github:0@users.invalid" {
		t.Fatalf("email = %s", AccountEmail("github:0"))
	}
	if LocalSession.Hours() != 30*24 || DemoSession.Hours() != 48 {
		t.Fatalf("sessions = %v, %v", LocalSession, DemoSession)
	}
}
