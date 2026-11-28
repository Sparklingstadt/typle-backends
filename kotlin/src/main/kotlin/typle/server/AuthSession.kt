package typle.server

import typle.auth.AuthCookies
import typle.auth.CachePayload
import typle.auth.CookieCache
import typle.auth.chunkedCookieNames
import typle.auth.expireCookie
import typle.auth.readChunkedCookie
import typle.auth.reloginSetCookie
import typle.auth.setCookie

// server/internal/web/auth_getsession.go and auth_signout.go: GET /api/auth/get-session and POST /api/auth/sign-out, as
// better-auth/dist/api/routes/session.mjs and sign-out.mjs answer them with typle-r's settings (src/server/betterAuth.ts):
// the cookie cache on with the compact strategy, no cookieRefreshCache, and disableSessionRefresh, so that a login is
// never extended.

/**
 * GET /api/auth/get-session: { session, user } or null, with 200 unless reading the session fails (500
 * FAILED_TO_GET_SESSION, getSession's catch: the database, or a session_data that decodeCookieCache throws on), never
 * cached (Cache-Control: no-store):
 *
 *  - no session_token cookie, or one whose signature does not check out: null;
 *  - a session_data cookie (whole, or its parts) that checks out, is of this token and has not ended: its rows, without
 *    the database (unless the query says disableCookieCache); one that does not is removed, and the rows are read;
 *  - no row, or one that ended before now: the login cookies are removed (deleteSessionCookie) and null is answered; an
 *    ended row is deleted;
 *  - a row: its rows are answered and a new session_data is set (not for a browser that was not to remember, which has
 *    the dont_remember cookie, nor with disableRefresh in the query).
 *
 * The demo account is answered like anyone: only the routes of the account's data refuse it without DEMO_LOGIN.
 */
internal fun AuthRoutes.getSession(request: Request): Response {
    val answer = AuthAnswer()
    answer.header("Cache-Control", "no-store")
    answer.header("Pragma", "no-cache")
    val settings = ready(request, answer)
    val header = request.header("Cookie")
    val cookies = Account.parseCookies(header ?: "")
    val names = AuthCookies.of(settings.secure, settings.cookieCacheSeconds)
    val token = cookies[names.token.name]?.let { Sessions.token(it, settings.secret) } ?: return answer.json(200, "null")
    val now = now()
    try {
        val data = readChunkedCookie(header, cookies, names.data.name)
        if (data != null && !queryFlag(request, "disableCookieCache")) {
            // decodeCookieCache throws (CookieCacheUnreadable) on a value that is not base64: getSession fails as a whole.
            val cached = CookieCache.decode(data, settings.secret, now)
            if (cached != null && cached.session.token == token) return answer.json(200, CookieCache.output(cached))
            answer.expire(names.data)
        }
        val dontRemember = cookies[names.dontRemember.name]?.let { Sessions.token(it, settings.secret) } != null
        val store = store ?: throw IllegalStateException("no database to read the session from")
        val found = store.findSession(token)
        if (found == null || found.session.expiresAt.isBefore(now)) {
            deleteSessionCookie(answer, header, settings)
            if (found != null) store.deleteSession(found.session.token)
            return answer.json(200, "null")
        }
        val payload = CachePayload(found.session, found.user)
        val body = CookieCache.output(payload)
        if (!dontRemember && !queryFlag(request, "disableRefresh")) {
            setCookieCache(answer, header, settings, CookieCache.encode(payload, settings.secret, settings.cookieCacheSeconds, now))
        }
        return answer.json(200, body)
    } catch (error: Exception) {
        report(request, error, "auth.get-session")
        return answer.json(500, FAILED_TO_GET_SESSION)
    }
}

/**
 * POST /api/auth/sign-out (sign-out.mjs and the sign-out hook of sidRelogin in src/server/sidLogin.ts): the body is read
 * and checked (post, then signOutBodySchema), the row of the session_token cookie is deleted (a database that fails is
 * told and the sign-out goes on, as Better Auth logs it), and the login cookies are removed. typle-r's providers have no
 * RP-initiated logout (disableProviderLogout), so the answer is {"success":true}, and the relogin cookie is left so that
 * the next Sparklingstadt ID login asks for the password.
 */
internal fun AuthRoutes.signOut(request: Request): Response {
    val answer = AuthAnswer()
    val settings = ready(request, answer)
    val body = post(request, settings)
    validateSignOutBody(body)
    val header = request.header("Cookie")
    val names = AuthCookies.of(settings.secure, settings.cookieCacheSeconds)
    val token = Account.parseCookies(header ?: "")[names.token.name]?.let { Sessions.token(it, settings.secret) }
    val store = store
    if (token != null && store != null) {
        try {
            store.deleteSession(token)
        } catch (error: Exception) {
            report(request, error, "auth.sign-out")
        }
    }
    deleteSessionCookie(answer, header, settings)
    answer.set(reloginSetCookie(settings.secure))
    return answer.json(200, """{"success":true}""")
}

/**
 * signOutBodySchema of sign-out.mjs: an optional object whose callbackURL and state are strings and disableRedirect a
 * boolean (absent members are fine, other members are let through).
 */
private fun validateSignOutBody(body: AuthBody) {
    val issues = Validation()
    if (issues.expectObject(body, optional = true) && body.defined) {
        issues.expect(body.fields, "callbackURL", "string")
        issues.expect(body.fields, "disableRedirect", "boolean")
        issues.expect(body.fields, "state", "string")
    }
    issues.answer()
}

/**
 * deleteSessionCookie of better-auth/dist/cookies/index.mjs: the session_token and session_data cookies are removed
 * (expireCookie, which drops what was set for them so far), then each session_data cookie or part the request had
 * (the session store's clean()), then dont_remember.
 */
private fun deleteSessionCookie(answer: AuthAnswer, header: String?, settings: LoginSettings) {
    val names = AuthCookies.of(settings.secure, settings.cookieCacheSeconds)
    answer.expire(names.token)
    answer.expire(names.data)
    for (name in chunkedCookieNames(header, names.data.name)) answer.set(expireCookie(names.data.copy(name = name)))
    answer.expire(names.dontRemember)
}

/**
 * setCookieCache's store.chunk(): the session_data cookie and its parts the request had are removed, in the request's
 * order, the new value taking the place of the whole cookie's removal when the request had it, and coming last when it
 * had only parts or none; a browser that was not to remember (dontRemember) gets it without a Max-Age. (The value is
 * written whole: typle-r's rows are far below the 4 KB a cookie holds.)
 */
internal fun setCookieCache(answer: AuthAnswer, header: String?, settings: LoginSettings, value: String, dontRemember: Boolean = false) {
    val data = AuthCookies.of(settings.secure, settings.cookieCacheSeconds).data.let { if (dontRemember) it.copy(maxAge = null) else it }
    val cookie = setCookie(data, value)
    var placed = false
    for (name in chunkedCookieNames(header, data.name)) {
        if (name == data.name) {
            answer.set(cookie)
            placed = true
        } else {
            answer.set(expireCookie(data.copy(name = name)))
        }
    }
    if (!placed) answer.set(cookie)
}
