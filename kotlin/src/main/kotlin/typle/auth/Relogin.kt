package typle.auth

// server/internal/auth/relogin.go: the relogin cookie of src/server/sidLogin.ts.

/**
 * SID_RELOGIN_COOKIE of src/server/sidLogin.ts: the cookie that makes the next Sparklingstadt ID login ask for the
 * password (prompt=login). A sign-out that went through leaves it; a Sparklingstadt ID login that made a session removes
 * it.
 */
const val SID_RELOGIN_COOKIE = "typle-sid-relogin"

/** RELOGIN_MAX_AGE: the longest a login lasts (30 days). */
private const val RELOGIN_MAX_AGE = 30 * 24 * 3600

/**
 * The cookie with reloginAttributes of sidLogin.ts: Path=/, HttpOnly, SameSite=Lax, and Secure when AUTH_URL is HTTPS.
 * Its name has no __Secure- prefix.
 */
private fun reloginCookie(secure: Boolean, maxAge: Int) = Cookie(SID_RELOGIN_COOKIE, "/", maxAge, true, secure, "Lax")

/** The Set-Cookie value that leaves the relogin cookie (typle-sid-relogin=1, for 30 days), as sidRelogin's sign-out hook sets it. */
fun reloginSetCookie(secure: Boolean): String = setCookie(reloginCookie(secure, RELOGIN_MAX_AGE), "1")

/** The Set-Cookie value that removes it (Max-Age=0), as the Sparklingstadt ID callback hook sets it. */
fun reloginExpire(secure: Boolean): String = setCookie(reloginCookie(secure, 0), "")

/**
 * The relogin cookie withSidRelogin (src/server/sidLogin.ts) appends to the answer of POST /api/account/signout-everywhere
 * once it went through: the attributes in that function's own order (Path, HttpOnly, SameSite, Secure, Max-Age), not the
 * order of the cookie the sign-out hook of Better Auth sets (reloginSetCookie).
 */
fun reloginAfterSignOutEverywhere(secure: Boolean): String =
    "$SID_RELOGIN_COOKIE=1; Path=/; HttpOnly; SameSite=Lax${if (secure) "; Secure" else ""}; Max-Age=$RELOGIN_MAX_AGE"
