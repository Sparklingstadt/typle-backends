package auth

import "time"

// User is a made-up account of a login that has no provider behind it: the user row's id, name and image.
type User struct{ ID, Name, Image string }

// LocalUser is the account of the local login (LOCAL_USER of src/server/localLogin.ts): github:0, of no GitHub user.
var LocalUser = User{ID: "github:0", Name: "ローカル練習用", Image: ""}

// DemoUser is the shared demo account (DEMO_USER of src/server/demoLogin.ts).
var DemoUser = User{ID: "demo:shared", Name: "デモアカウント", Image: ""}

// AccountEmail is the address made up for an account ID (accountEmail of src/server/authUser.ts), so that Better Auth
// never sees two users with one address.
func AccountEmail(id string) string { return id + "@users.invalid" }

// LocalSession is how long a local login lasts: typle-r's session.expiresIn, 30 days.
const LocalSession = 30 * 24 * time.Hour
