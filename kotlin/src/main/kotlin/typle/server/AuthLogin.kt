package typle.server

import typle.auth.AuthCookies
import typle.auth.CachePayload
import typle.auth.CookieCache
import typle.auth.DEMO_SESSION
import typle.auth.DEMO_USER
import typle.auth.LOCAL_SESSION
import typle.auth.LOCAL_USER
import typle.auth.Limiter
import typle.auth.LoginUser
import typle.auth.UserRow
import typle.auth.accountEmail
import typle.auth.clientIp
import typle.auth.setCookie
import typle.lib.jsObject
import typle.lib.JsonWriter
import typle.lib.jsTrim
import java.time.Duration
import java.time.Instant

// server/internal/web/auth_login.go, auth_local.go and auth_demo.go: POST /api/auth/sign-in/local and sign-in/demo
// (src/server/localLogin.ts, src/server/demoLogin.ts), formCsrfMiddleware in front of them, and Better Auth's rate limiter
// in front of every /api/auth path.

/** BASE_ERROR_CODES.CROSS_SITE_NAVIGATION_LOGIN_BLOCKED of @better-auth/core/error. */
const val CROSS_SITE_BLOCKED = """{"message":"Cross-site navigation login blocked. This request appears to be a CSRF attack.","code":"CROSS_SITE_NAVIGATION_LOGIN_BLOCKED"}"""

/** The body of the 429 that onRequestRateLimit answers. */
const val TOO_MANY_REQUESTS = """{"message":"Too many requests. Please try again later."}"""

/**
 * formCsrfMiddleware (validateFormCsrf of better-auth/dist/api/middlewares/origin-check.mjs), which guards the logins that
 * need no session to ride on:
 *
 *  - with a Cookie header, the origin is checked as for any write (validateOrigin);
 *  - with Sec-Fetch-Site, -Mode or -Dest, a cross-site navigation is refused with 403, and any other request has its
 *    origin checked even without a cookie;
 *  - with only an Origin or a Referer, the origin is checked;
 *  - with none of them (a script that is no browser) it goes through.
 *
 * It answers (throws Answered) with the APIError's body unless the request goes on.
 */
internal fun AuthRoutes.formCsrf(request: Request, settings: LoginSettings) {
    if (request.header("Cookie") != null) return checkOrigin(request, settings, force = false)
    val site = request.header("Sec-Fetch-Site")
    val mode = request.header("Sec-Fetch-Mode")
    val dest = request.header("Sec-Fetch-Dest")
    if (listOf(site, mode, dest).any { it != null && it.jsTrim().isNotEmpty() }) {
        if (site == "cross-site" && mode == "navigate") throw Answered(AuthAnswer().json(403, CROSS_SITE_BLOCKED))
        return checkOrigin(request, settings, force = true)
    }
    if (!request.header("Origin").isNullOrEmpty() || !request.header("Referer").isNullOrEmpty()) checkOrigin(request, settings, force = true)
}

/**
 * onRequestRateLimit of better-auth/dist/api/rate-limiter/index.mjs, which runs on every /api/auth request before anything
 * else does. It is on only when NODE_ENV is production (rateLimit.enabled's default). A request over its limit is answered
 * 429 with Better Auth's body and X-Retry-After; null when the request goes on.
 */
fun rateLimit(limiter: Limiter, request: Request, nodeEnv: String): Response? {
    if (nodeEnv != "production") return null
    // normalizePathname: below the base path, without trailing slashes.
    val path = request.path.removePrefix("/api/auth").trimEnd('/').ifEmpty { "/" }
    val decision = limiter.allow(path, clientIp(request.header("X-Forwarded-For")))
    if (decision.allowed) return null
    return AuthAnswer().apply { header("X-Retry-After", decision.retryAfter.toString()) }.json(429, TOO_MANY_REQUESTS)
}

/**
 * The ipAddress a new session records: getIP of the request's headers, "" when none can be trusted (createSession of the
 * internal adapter), and 127.0.0.1 in development and test.
 */
internal fun sessionAddress(request: Request, settings: LoginSettings): String {
    val ip = clientIp(request.header("X-Forwarded-For"))
    if (ip.isNotEmpty()) return ip
    return if (settings.nodeEnv in setOf("dev", "development", "test")) "127.0.0.1" else ""
}

/** POST /api/auth/sign-in/local (src/server/localLogin.ts): the made-up login for development on this machine, github:0 for 30 days. */
internal fun AuthRoutes.localLogin(request: Request): Response = signIn(request, LOCAL_USER, LOCAL_SESSION, "auth.sign-in.local", null)

/**
 * POST /api/auth/sign-in/demo (src/server/demoLogin.ts): the shared demo account's login, a session of 2 days. The first
 * time the user is made, demoCreated is called (the demo account gets its sample without waiting for the day's reset).
 */
internal fun AuthRoutes.demoLogin(request: Request): Response = signIn(request, DEMO_USER, DEMO_SESSION, "auth.sign-in.demo", demoCreated)

/**
 * The endpoint of the logins that need no provider (localLogin and demoLogin of src/server): after the body and
 * originCheckMiddleware (post), and formCsrfMiddleware, it finds the user or makes it (email_verified, its address made up
 * by accountEmail; created is called then, if not null), starts a session of lifetime and sets the cookies as
 * setSessionCookie does, and answers { user: { id, name, image } }. A failure of the database or of created is told under
 * operation and answered as better-call answers an error that is no APIError: 500 without a body, with no cookie and no
 * session (the cookies are set only at the end).
 */
private fun AuthRoutes.signIn(request: Request, user: LoginUser, lifetime: Duration, operation: String, created: (() -> Unit)?): Response {
    // The body and originCheckMiddleware come first (post), as Better Auth's router runs them before the endpoint's own
    // middleware. The endpoints have no body schema: whatever JSON parses is taken.
    val settings = ready(request)
    post(request, settings)
    formCsrf(request, settings)
    fun failed(error: Throwable): Response {
        report(request, error, operation)
        return AuthAnswer().empty(500)
    }
    val store = store ?: return failed(IllegalStateException("no database to make the session in"))
    try {
        var row = store.findUser(user.id)
        if (row == null) {
            var call = created
            try {
                row = store.createUser(UserRow(id = user.id, name = user.name, email = accountEmail(user.id), emailVerified = true, image = user.image,
                    createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH))
            } catch (error: Exception) {
                // A request that came in at the same time may have made the user first: it is then the one to call created.
                row = try { store.findUser(user.id) } catch (_: Exception) { null } ?: return failed(error)
                call = null
            }
            call?.invoke()
        }
        val at = now()
        val started = store.createSession(user.id, at.plus(lifetime), sessionAddress(request, settings), request.header("User-Agent") ?: "")
        val answer = AuthAnswer()
        setSessionCookies(request, answer, settings, CachePayload(started, row), at)
        val body = JsonWriter.stringify(jsObject("user" to jsObject("id" to row.id, "name" to row.name, "image" to (row.image ?: ""))))
        return answer.json(200, body)
    } catch (error: Exception) {
        return failed(error)
    }
}

/**
 * The cookies of a session that was just made, as setSessionCookie (better-auth/dist/cookies) sets them: the signed token,
 * lasting as the login does unless the browser was not to remember (dont_remember), when it ends with the browser, the
 * dont_remember cookie is set again and the cache has no Max-Age (60 s); then the cache of the session and its user (which
 * also removes the parts of an older session_data that the request had, as the session store's chunk() does). A login that
 * says itself whether the browser is to remember it (rememberMe of sign-in/email) gives remember; a dont_remember cookie of
 * an earlier login is removed when it is.
 */
internal fun setSessionCookies(request: Request, answer: AuthAnswer, settings: LoginSettings, payload: CachePayload, now: Instant, remember: Boolean? = null) {
    val header = request.header("Cookie")
    val names = AuthCookies.of(settings.secure, settings.cookieCacheSeconds)
    val had = Account.parseCookies(header ?: "")[names.dontRemember.name]?.let { Sessions.token(it, settings.secret) } != null
    val dontRemember = if (remember == null) had else !remember
    val token = if (dontRemember) names.token.copy(maxAge = null) else names.token
    answer.set(setCookie(token, Sessions.sign(payload.session.token, settings.secret)))
    if (dontRemember) answer.set(setCookie(names.dontRemember, Sessions.sign("true", settings.secret)))
    else if (had) answer.expire(names.dontRemember)
    val cacheAge = if (dontRemember) 0 else settings.cookieCacheSeconds
    setCookieCache(answer, header, settings, CookieCache.encode(payload, settings.secret, cacheAge, now), dontRemember)
}
