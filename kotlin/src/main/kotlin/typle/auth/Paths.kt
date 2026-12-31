package typle.auth

// server/internal/auth/paths.go: the pure logic of the logins answered under /api/auth, as typle-r's Better Auth setup
// (src/server/betterAuth.ts, src/server/authPaths.ts) does it. No HTTP handlers here: package typle.server serves them.

private const val BASE_PATH = "/api/auth"
private const val LOCAL_LOGIN = "/sign-in/local"
private const val DEMO_LOGIN = "/sign-in/demo"

/** Each path the logins use, by its method, as ALLOWED of src/server/authPaths.ts. */
private val allowed = setOf(
    "GET /get-session",
    "POST /sign-out",
    "POST /sign-in/social",
    "GET /callback/github",
)

/** EMAIL_LOGIN of src/server/authPaths.ts: the paths of the email login, answered only when it is on. */
private val emailLogin = setOf(
    "POST /sign-up/email",
    "POST /sign-in/email",
    "POST /send-verification-email",
    "POST /confirm-email",
    "POST /request-password-reset",
    "POST /reset-password",
    "POST /change-password",
)

/**
 * Whether method and path (the URL's, as received) are one /api/auth answers: authPathAllowed of src/server/authPaths.ts.
 * Every other one answers 404 notFound.
 */
fun pathAllowed(method: String, path: String, localLoginOn: Boolean, demoLoginOn: Boolean, emailLoginOn: Boolean): Boolean {
    if (!path.startsWith("$BASE_PATH/")) return false
    val rest = path.substring(BASE_PATH.length)
    if (method == "POST" && rest == LOCAL_LOGIN) return localLoginOn
    if (method == "POST" && rest == DEMO_LOGIN) return demoLoginOn
    if ("$method $rest" in emailLogin) return emailLoginOn
    return "$method $rest" in allowed
}

/**
 * How long the cookie cache serves a session without asking the database: 300, which COOKIE_CACHE_SECONDS may only
 * shorten. A value that is not a whole number of seconds from 1 to 300 is ignored (cookieCacheSeconds of
 * src/server/betterAuth.ts).
 */
fun cookieCacheSeconds(value: String): Int {
    if (value.isEmpty() || value.any { it !in '0'..'9' }) return 300
    val seconds = value.toIntOrNull() ?: return 300
    return if (seconds in 1..300) seconds else 300
}

/** The client ID and secret of an OAuth provider (the GitHub login). */
data class OAuthClient(val id: String, val secret: String)

/** The URLs of the GitHub login, replaced by the tests. */
data class GitHubEndpoints(val authorize: String, val token: String, val user: String) {
    companion object {
        /** GitHub's own. */
        val DEFAULT = GitHubEndpoints(
            authorize = "https://github.com/login/oauth/authorize",
            token = "https://github.com/login/oauth/access_token",
            user = "https://api.github.com/user",
        )
    }
}
