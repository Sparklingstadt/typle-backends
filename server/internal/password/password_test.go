package password

import (
	"context"
	"encoding/json"
	"os"
	"testing"
)

// The hashes of the fixture are ones Better Auth verifies (scripts/make-email-fixtures.cjs).
func TestVerifyReadsBetterAuthsHashes(t *testing.T) {
	data, err := os.ReadFile("../../../tests/generated/email-login.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixture struct {
		Passwords []struct{ Password, Hash string }
	}
	if err := json.Unmarshal(data, &fixture); err != nil || len(fixture.Passwords) == 0 {
		t.Fatalf("fixture: %v", err)
	}
	ctx := context.Background()
	for _, item := range fixture.Passwords {
		if ok, err := Verify(ctx, item.Hash, item.Password); !ok || err != nil {
			t.Errorf("Verify(%q) = %v, %v", item.Password, ok, err)
		}
		if ok, err := Verify(ctx, item.Hash, item.Password+"x"); ok || err != nil {
			t.Errorf("Verify of another password = %v, %v", ok, err)
		}
	}
}

func TestHashIsVerified(t *testing.T) {
	ctx := context.Background()
	hash, err := Hash(ctx, "first password 1!")
	if err != nil || len(hash) != 32+1+128 {
		t.Fatalf("Hash = %q, %v", hash, err)
	}
	if ok, err := Verify(ctx, hash, "first password 1!"); !ok || err != nil {
		t.Fatalf("Verify = %v, %v", ok, err)
	}
	for _, broken := range []string{"", "abc", ":abc", "abc:"} {
		if _, err := Verify(ctx, broken, "x"); err == nil {
			t.Errorf("Verify(%q) has no error", broken)
		}
	}
}
