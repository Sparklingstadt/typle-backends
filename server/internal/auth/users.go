package auth

import (
	"regexp"
	"strings"
	"unicode"
)

// The user an OAuth login makes (typle-r's src/server/authUser.ts and the databaseHooks of src/server/betterAuth.ts).

const accountEmailSuffix = "@users.invalid"

// accountID is ACCOUNT_ID of src/server/authUser.ts: the forms of an account ID.
var accountID = regexp.MustCompile(`^(github:\d+|sid:[a-z0-9]{1,64}|demo:shared)$`)

// AccountIDFromEmail is accountIdFromEmail: the account ID an address made by AccountEmail stands for, or "" for any
// other address. typle-r's user-create hook takes the new user's id from it, and refuses (throws) when there is none.
func AccountIDFromEmail(email string) string {
	id, ok := strings.CutSuffix(email, accountEmailSuffix)
	if !ok || !accountID.MatchString(id) {
		return ""
	}
	return id
}

// jsSpace is what String.prototype.trim removes: Unicode's spaces and line ends, and U+FEFF, but not U+0085.
func jsSpace(r rune) bool { return r == '\uFEFF' || r != '\u0085' && unicode.IsSpace(r) }

// trimJS is String.prototype.trim.
func trimJS(s string) string { return strings.TrimFunc(s, jsSpace) }
