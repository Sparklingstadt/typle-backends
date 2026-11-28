package typle.auth

import java.time.Duration

// server/internal/auth/local.go and demo.go: the made-up accounts of the logins that have no provider behind them
// (src/server/localLogin.ts, src/server/demoLogin.ts, src/server/authUser.ts).

/** A made-up account: the user row's id, name and image. */
data class LoginUser(val id: String, val name: String, val image: String)

/** The account of the local login (LOCAL_USER of src/server/localLogin.ts): github:0, of no GitHub user. */
val LOCAL_USER = LoginUser("github:0", "ローカル練習用", "")

/** The shared demo account (DEMO_USER of src/server/demoLogin.ts). */
val DEMO_USER = LoginUser("demo:shared", "デモアカウント", "")

/** The address made up for an account ID (accountEmail of src/server/authUser.ts), so that Better Auth never sees two users with one address. */
fun accountEmail(id: String): String = "$id@users.invalid"

/** How long a local login lasts: typle-r's session.expiresIn, 30 days. */
val LOCAL_SESSION: Duration = Duration.ofDays(30)

/**
 * How long a demo login lasts (DEMO_SESSION_MS of src/server/demoLogin.ts): 2 days instead of the usual 30, long enough to
 * outlive one daily reset, short enough that the shared account's sessions do not pile up.
 */
val DEMO_SESSION: Duration = Duration.ofDays(2)

/** ACCOUNT_ID of src/server/authUser.ts: the forms of an account ID. */
private val ACCOUNT_ID = Regex("^(github:\\d+|sid:[a-z0-9]{1,64}|demo:shared)$")

/**
 * accountIdFromEmail of src/server/authUser.ts: the account ID an address made by accountEmail stands for, or null for
 * any other address. typle-r's user-create hook takes the new user's id from it, and refuses (throws) when there is none.
 */
fun accountIdFromEmail(email: String): String? {
    if (!email.endsWith("@users.invalid")) return null
    return email.removeSuffix("@users.invalid").takeIf { ACCOUNT_ID.matches(it) }
}
