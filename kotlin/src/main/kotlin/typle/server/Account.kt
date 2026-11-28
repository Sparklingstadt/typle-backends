package typle.server

import typle.auth.AuthCookies
import typle.auth.CookieCache
import typle.auth.readChunkedCookie
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

// src/server/account.ts: who a request is signed in as, the Better Auth session its cookie names.

/** Reads the user of a Better Auth session by its token, while the session has not expired at now; null otherwise. */
fun interface SessionSource {
    fun sessionUser(token: String, now: Instant): Session?
}

object Account {
    /**
     * The shared demo account's ID (src/server/demoLogin.ts). Its sessions stop working when its login is turned off
     * (DEMO_LOGIN), not only new logins.
     */
    const val DEMO_ACCOUNT_ID = "demo:shared"

    /**
     * The cookies of the Cookie header by name, as better-call's parseCookies reads them: the first pair of each name
     * wins, names and values are trimmed, and a value that starts with a double quote loses its first and last
     * character. The values are not decoded here (Sessions.token and readChunkedCookie do).
     */
    fun cookies(request: Request): Map<String, String> = parseCookies(request.header("Cookie") ?: "")

    /** better-call's parseCookies of a Cookie header (cookies). */
    fun parseCookies(header: String): Map<String, String> {
        val cookies = LinkedHashMap<String, String>()
        var index = 0
        while (index < header.length) {
            val eq = header.indexOf('=', index)
            if (eq < 0) break
            var end = header.indexOf(';', index)
            if (end < 0) end = header.length
            else if (end < eq) {
                index = header.lastIndexOf(';', eq - 1) + 1
                continue
            }
            val key = header.substring(index, eq).trim(::isJsWhite)
            if (key !in cookies) {
                val value = header.substring(eq + 1, end).trim(::isJsWhite)
                cookies[key] = if (value.startsWith('"')) value.substring(1, maxOf(1, value.length - 1)) else value
            }
            index = end + 1
        }
        return cookies
    }

    /** The value of the first cookie named name in the Cookie header (cookies), not decoded. */
    fun cookieValue(request: Request, name: String): String? = cookies(request)[name]

    private fun isJsWhite(c: Char) = typle.lib.isJsSpace(c)

    /**
     * The sessions are Better Auth's rows (typle_auth_sessions, migration 0042 of typle-r), read as Better Auth's
     * findSession and getSession read them: the session's row and its user's, only while the session has not expired
     * (expires_at not before now). Signing out of every device deletes the user's rows.
     */
    fun databaseSessions(db: Database) = SessionSource { token, now ->
        db.withConnection { c ->
            c.query(
                """SELECT u.id, u.name, u.image FROM typle_auth_sessions s
        JOIN typle_auth_users u ON u.id = s.user_id WHERE s.token = ? AND s.expires_at >= ?""",
                token, OffsetDateTime.ofInstant(now, ZoneOffset.UTC),
            ) { rows -> if (rows.next()) Session(rows.getString(1), rows.getString(2), rows.getString(3) ?: "") else null }
        }
    }

    sealed interface SignedIn
    class User(val user: Session) : SignedIn
    class Refusal(val response: Response) : SignedIn

    /**
     * signedIn of src/server/account.ts, for a request that reads or changes the account's data: loginRequired without
     * a session cookie, with one whose signature does not check out, or with one of no session or an expired one;
     * databaseUnavailable when the session cannot be read (also without BETTER_AUTH_SECRET, as Better Auth then fails to
     * start in typle-r), as the data cannot be either. No cookie is set or removed: typle-r reads the session through
     * auth.api.getSession, whose cookies do not reach the answer. Unless fresh, a session_data cookie (Better Auth's
     * cookie cache) of the same token that checks out answers without the session row, as getSession answers from it
     * until it ends; so a session deleted by signing out of every device still opens the data for up to
     * COOKIE_CACHE_SECONDS. fresh reads the row (getSession with disableCookieCache), for what a revoked session must not
     * do. A session_data that getSession throws on (CookieCacheUnreadable) is databaseUnavailable, as typle-r answers
     * getSession's failure. The demo account is refused without DEMO_LOGIN either way.
     */
    fun signedIn(request: Request, sessions: SessionSource?, settings: LoginSettings, fresh: Boolean, now: Instant = Instant.now()): SignedIn {
        if (settings.secret.isEmpty()) {
            Report.failure(request, IllegalStateException("BETTER_AUTH_SECRET is not set"), "session.check")
            return Refusal(Answers.refuse(503, "databaseUnavailable"))
        }
        val cookies = cookies(request)
        val token = cookies[settings.cookieName]?.let { Sessions.token(it, settings.secret) }
            ?: return Refusal(Answers.refuse(401, "loginRequired"))
        val user = try {
            if (sessions == null) throw IllegalStateException("no database to read the session from")
            (if (fresh) null else cachedUser(request.header("Cookie"), cookies, token, settings, now)) ?: sessions.sessionUser(token, now)
        } catch (error: Exception) {
            Report.failure(request, error, "session.check")
            return Refusal(Answers.refuse(503, "databaseUnavailable"))
        }
        if (user == null || (user.sub == DEMO_ACCOUNT_ID && !settings.demoLogin)) return Refusal(Answers.refuse(401, "loginRequired"))
        return User(user)
    }

    /**
     * The user of the request's session_data cookie, as getSession reads it before the session row: the cookie (whole,
     * or joined from its parts) must check out under the secret (CookieCache.decode), not have ended, and be of the
     * session whose token the session_token cookie names.
     */
    private fun cachedUser(header: String?, cookies: Map<String, String>, token: String, settings: LoginSettings, now: Instant): Session? {
        val name = AuthCookies.of(settings.secure, settings.cookieCacheSeconds).data.name
        val value = readChunkedCookie(header, cookies, name) ?: return null
        val cached = CookieCache.decode(value, settings.secret, now) ?: return null
        if (cached.session.token != token) return null
        return Session(cached.user.id, cached.user.name, cached.user.image ?: "")
    }
}

/** src/server/report.ts: a failure answered with a 503, in the log, as the Next.js routes do. */
object Report {
    fun failure(request: Request, error: Throwable, operation: String) {
        System.err.println("${request.method} ${request.path}: $operation: $error")
    }
}
