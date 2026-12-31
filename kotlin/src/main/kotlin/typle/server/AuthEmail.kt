package typle.server

import typle.auth.AuthCookies
import typle.auth.CachePayload
import typle.auth.ConfirmToken
import typle.auth.CookieCache
import typle.auth.EMAIL_SESSION
import typle.auth.EmailLimits
import typle.auth.Limit
import typle.auth.Password
import typle.auth.RESET_LIFETIME
import typle.auth.UNREMEMBERED_SESSION
import typle.auth.UserRow
import typle.auth.expireCookie
import typle.auth.isEmailAccount
import typle.auth.limitIp
import typle.auth.newEmailAccountId
import typle.auth.passwordProblem
import typle.auth.passwordTooLong
import typle.auth.realEmail
import typle.auth.returnPath
import typle.auth.setCookie
import typle.auth.signupCookie
import typle.auth.zodEmail
import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonWriter
import typle.mail.Locales
import typle.mail.Mail
import typle.mail.Mailer
import java.time.Instant

// server/internal/web/auth_email.go: the login with an email address and a password, Better Auth's endpoints
// (better-auth/dist/api/routes/sign-up.mjs, sign-in.mjs, password.mjs, email-verification.mjs and update-user.mjs) with the
// hooks typle-r puts around them and the endpoint it adds (src/server/emailLogin.ts). No answer tells whether an address
// has an account. For each request the order is: the body and its origin (post), the hook before, the body schema, formCsrf
// where the endpoint has it, the endpoint, the hook after.

/** What the email login needs besides the logins' own rows. background runs the sending of a mail beside the answer. */
class EmailLogin(val store: EmailStore?, val mailer: Mailer, val background: (() -> Unit) -> Unit)

private const val STATUS_TRUE = """{"status":true}"""

// The APIErrors of these endpoints, { message, code } of BASE_ERROR_CODES.
private const val INVALID_EMAIL = """{"message":"Invalid email","code":"INVALID_EMAIL"}"""
private const val INVALID_PASSWORD = """{"message":"Invalid password","code":"INVALID_PASSWORD"}"""
private const val INVALID_TOKEN = """{"message":"Invalid token","code":"INVALID_TOKEN"}"""
private const val INVALID_EMAIL_OR_PASSWORD = """{"message":"Invalid email or password","code":"INVALID_EMAIL_OR_PASSWORD"}"""
private const val EMAIL_NOT_VERIFIED = """{"message":"Email not verified","code":"EMAIL_NOT_VERIFIED"}"""
private const val PASSWORD_TOO_LONG = """{"message":"Password too long","code":"PASSWORD_TOO_LONG"}"""
private const val USER_NOT_FOUND = """{"message":"User not found","code":"USER_NOT_FOUND"}"""
private const val FAILED_TO_CREATE_USER = """{"message":"Failed to create user","code":"FAILED_TO_CREATE_USER"}"""
private const val CREDENTIAL_ACCOUNT_NOT_FOUND = """{"message":"Credential account not found","code":"CREDENTIAL_ACCOUNT_NOT_FOUND"}"""
private const val UNAUTHORIZED = """{"message":"Unauthorized","code":"UNAUTHORIZED"}"""
private const val WEAK_PASSWORD = """{"message":"The new password does not meet the rule","code":"WEAK_PASSWORD"}"""
private const val MAILS_USED_UP = """{"message":"Too many requests"}"""

private const val RESET_IDENTIFIER = "reset-password:"
private const val RESET_TOKEN_LENGTH = 24
private const val RESEND_FLOOR_MS = 500L

/** One request to the email login: what its endpoints share. */
private class EmailRequest(
    val routes: AuthRoutes, val request: Request, val settings: LoginSettings, val email: EmailLogin, val db: EmailStore, val rows: AuthStore,
    val body: AuthBody, val operation: String,
) {
    val answer = AuthAnswer()
    val now: Instant = routes.now()
    val ip = limitIp(request.header("X-Forwarded-For"))
    val fields: JsObject get() = body.fields

    /** The body's field name when it is a string. */
    fun text(name: String) = fields[name] as? String

    /** Answers with status and body, and the cookies set so far, which an APIError keeps too. */
    fun refuse(status: Int, body: String): Nothing = throw Answered(answer.json(status, body))

    /** The first thing the hook before looks at: the address of the body, trimmed and lower-cased. */
    fun address(): String = realEmail(text("email") ?: "") ?: refuse(400, INVALID_EMAIL)

    /** Counts a hit of the client and one of the address; the limit of the two that refused it, null when both allowed it. */
    fun reserve(client: Limit, address: Limit): Limit? {
        if (!db.countHit(client, now)) return client
        if (db.countHit(address, now)) return null
        // A blocked address does not use up the client's share.
        db.undoHit(client.key, now)
        return address
    }

    /** reserve of the limits of failed logins: whether the attempt may go on. */
    fun mayTry(email: String) = reserve(EmailLimits.loginFailIp(ip), EmailLimits.loginFailEmail(email)) == null

    /** Takes an attempt that turned out right back from the limits of failed logins. */
    fun forgive(email: String) {
        db.clearHits(EmailLimits.loginFailEmail(email).key)
        db.undoHit(EmailLimits.loginFailIp(ip).key, now)
    }

    /**
     * Counts a mail that address asks for: 429 when the client has had its mails. False when the address has had its own:
     * nothing is to be done then, and the answer must not say so.
     */
    fun mayMail(address: String): Boolean {
        val client = EmailLimits.mailIp(ip)
        val refusedBy = reserve(client, EmailLimits.mailTarget(address))
        if (refusedBy == client) refuse(429, MAILS_USED_UP)
        return refusedBy == null
    }

    val locale get() = Locales.of(request.header("Cookie"))

    /**
     * Sends the mail beside the answer, so that neither its time nor a failure tells whether the address has an account,
     * counted in the day's cap of all mail first. What it logs names neither the address nor the link.
     */
    fun send(to: String, mail: Mail) = email.background {
        try {
            val at = routes.now()
            if (!db.countHit(EmailLimits.mailDaily(email.mailer.scope, at), at)) throw IllegalStateException("the mails of the day are used up")
            email.mailer.send(to, mail)
            db.pruneLimits(at)
        } catch (error: Exception) {
            routes.report(request, error, "auth.mail")
        }
    }

    /** sendVerificationEmail: the link to the app's own page, with the page to come back to. */
    fun sendConfirmation(address: String, userId: String) {
        val callback = text("callbackURL")?.ifEmpty { null } ?: "/"
        val token = ConfirmToken.make(settings.secret, address, userId, now)
        send(address, Mail.verify(locale, "${settings.origin}/verified?returnTo=${Sessions.encodeURIComponent(returnPath(callback))}#token=$token"))
    }

    /** Names the account this browser signed up in a cookie; one that was not made gets an ID that leads to none, so that the answers look alike. */
    fun rememberSignup(userId: String = newEmailAccountId()) = answer.set(setCookie(signupCookie(settings.secure), Sessions.sign(userId, settings.secret)))

    /** Starts a session of user and sets its cookies; remember null leaves it to the dont_remember cookie. */
    fun start(user: UserRow, remember: Boolean? = null) = rows.createSession(
        user.id, now.plus(if (remember == false) UNREMEMBERED_SESSION else EMAIL_SESSION), sessionAddress(request, settings), request.header("User-Agent") ?: "",
    ).also { setSessionCookies(request, answer, settings, CachePayload(it, user), now, remember) }
}

/** An email address against z.email() of a body schema. */
private fun Validation.expectEmail(email: String) {
    if (!zodEmail(email)) add("email", "Invalid email address")
}

/**
 * Answers a request of the email login with block. A failure that is no APIError is told and answered as better-call answers
 * one: 500 without a body or a cookie. form is whether the endpoint takes a form too.
 */
private fun AuthRoutes.email(request: Request, operation: String, form: Boolean = false, block: EmailRequest.() -> String): Response {
    val settings = ready(request)
    val login = email ?: return AuthAnswer().empty(500) // pathAllowed lets no request through without it.
    try {
        val db = login.store
        val rows = store
        if (db == null || rows == null) throw IllegalStateException("no database to read the accounts from")
        val q = EmailRequest(this, request, settings, login, db, rows, post(request, settings, form), operation)
        return q.answer.json(200, q.block())
    } catch (answered: Answered) {
        throw answered
    } catch (error: Exception) {
        report(request, error, operation)
        return AuthAnswer().empty(500)
    }
}

/**
 * POST /api/auth/sign-up/email. An address that has a confirmed account gets a notice instead of a link, and an account
 * nobody confirmed is replaced; the answer is the same for all.
 */
internal fun AuthRoutes.signUpEmail(request: Request): Response = email(request, "auth.sign-up.email", form = true) {
    val address = address()
    // A password that will be refused must not count, nor replace the account below.
    val password = text("password")
    if (password == null || passwordProblem(password)) refuse(400, INVALID_PASSWORD)
    if (!db.countHit(EmailLimits.signupIp(ip), now)) refuse(429, MAILS_USED_UP)
    if (!mayMail(address)) {
        rememberSignup()
        return@email STATUS_TRUE
    }
    // An account whose address was never confirmed may be someone else's attempt: it goes with its password and its link.
    db.deleteUnconfirmed(address)

    Validation().apply {
        expectEmail(address)
        expect(fields, "image", "string")
        expect(fields, "callbackURL", "string")
        expect(fields, "rememberMe", "boolean")
    }.answer()
    formCsrf(request, settings)
    val taken = db.user(address) != null
    // Made for an address that has an account too, so that both take as long.
    val hash = Password.hash(password)
    if (taken) {
        send(address, Mail.registered(locale, "${settings.origin}/signin"))
        rememberSignup()
    } else {
        val id = newEmailAccountId()
        try {
            db.createUser(id, address.substringBefore('@'), address, hash)
        } catch (error: UserNotCreated) {
            report(request, error, operation)
            refuse(422, FAILED_TO_CREATE_USER)
        }
        sendConfirmation(address, id)
        rememberSignup(id)
    }
    STATUS_TRUE
}

/**
 * POST /api/auth/sign-in/email. An attempt is counted before the password is checked, so that attempts sent together cannot
 * pass the limit, and a right password takes it back.
 */
internal fun AuthRoutes.signInEmail(request: Request): Response = email(request, "auth.sign-in.email", form = true) {
    val address = address()
    if (!mayTry(address)) refuse(401, INVALID_EMAIL_OR_PASSWORD)
    val password = text("password")
    Validation().apply {
        if (password == null) add("password", "Invalid input: expected string, received ${jsType(fields["password"], fields.containsKey("password"))}")
        expect(fields, "callbackURL", "string")
        expect(fields, "rememberMe", "boolean")
    }.answer()
    formCsrf(request, settings)
    if (!zodEmail(address)) refuse(400, INVALID_EMAIL)
    if (passwordTooLong(password!!)) refuse(400, PASSWORD_TOO_LONG)
    val found = db.user(address)
    if (found?.hash == null) {
        Password.hash(password) // As long as a check would take.
        refuse(401, INVALID_EMAIL_OR_PASSWORD)
    }
    if (!Password.verify(found.hash, password)) refuse(401, INVALID_EMAIL_OR_PASSWORD)
    if (!found.user.emailVerified) {
        // The password was right, though the address still has to be confirmed.
        forgive(address)
        refuse(403, EMAIL_NOT_VERIFIED)
    }
    val started = start(found.user, remember = fields["rememberMe"] != false)
    forgive(address)
    val callback = text("callbackURL")
    if (!callback.isNullOrEmpty()) answer.header("Location", callback)
    JsonWriter.stringify(JsObject().apply {
        put("redirect", !callback.isNullOrEmpty())
        put("token", started.token)
        if (callback != null) put("url", callback)
        put("user", CookieCache.userOutput(found.user))
    })
}

/**
 * POST /api/auth/send-verification-email, which asks for the link of a sign-up again. The hook hides the session of the
 * browser from it, so that a visitor signed in to another account can ask too. It never answers in less than half a second,
 * as Better Auth does.
 */
internal fun AuthRoutes.sendVerificationEmail(request: Request): Response = email(request, "auth.send-verification-email") {
    val address = address()
    if (!mayMail(address)) return@email STATUS_TRUE
    Validation().apply {
        expectEmail(address)
        expect(fields, "callbackURL", "string")
    }.answer()
    val started = System.nanoTime()
    val found = db.user(address)
    if (found != null && !found.user.emailVerified) sendConfirmation(address, found.user.id)
    val left = RESEND_FLOOR_MS - (System.nanoTime() - started) / 1_000_000
    if (left > 0) Thread.sleep(left)
    STATUS_TRUE
}

/**
 * POST /api/auth/confirm-email, typle-r's own: it confirms an address with the token of a mailed link and signs in. The link
 * only shows who has the mailbox, and someone else may have chosen the password of the account it names, so the browser must
 * be the one that signed the account up, or the password must come with the token; else the answer asks for it ("password").
 */
internal fun AuthRoutes.confirmEmail(request: Request): Response = email(request, "auth.confirm-email") {
    formCsrf(request, settings)
    val claims = ConfirmToken.read(text("token") ?: "", settings.secret, now) ?: refuse(400, INVALID_TOKEN)
    val user = rows.findUser(claims.userId)
    if (user == null || !isEmailAccount(user.id) || user.email != claims.email) refuse(400, INVALID_TOKEN)
    if (user.emailVerified) return@email """{"status":"confirmed"}"""

    val signup = signupCookie(settings.secure)
    val password = text("password")
    if (password != null) {
        val hash = if (mayTry(user.email)) db.passwordHash(user.id) else null
        if (hash == null || !Password.verify(hash, password)) refuse(401, INVALID_EMAIL_OR_PASSWORD)
        forgive(user.email)
    } else if (Account.cookieValue(request, signup.name)?.let { Sessions.token(it, settings.secret) } != user.id) {
        return@email """{"status":"password"}"""
    }

    // Another sign-up may have replaced the account since it was read.
    if (!db.confirmUser(user.id)) refuse(400, INVALID_TOKEN)
    start(user.copy(emailVerified = true))
    answer.set(expireCookie(signup))
    """{"status":"signedIn"}"""
}

/** POST /api/auth/request-password-reset, which mails the link that sets a new password. */
internal fun AuthRoutes.requestPasswordReset(request: Request): Response = email(request, "auth.request-password-reset") {
    val address = address()
    if (!mayMail(address)) return@email STATUS_TRUE
    Validation().apply {
        expectEmail(address)
        expect(fields, "redirectTo", "string")
    }.answer()
    val found = db.user(address)
    if (found == null) {
        rows.findVerification("dummy-verification-token") // A query for an address without an account too.
        return@email STATUS_TRUE
    }
    val token = generateId(RESET_TOKEN_LENGTH)
    rows.createVerification(RESET_IDENTIFIER + token, found.user.id, now.plus(RESET_LIFETIME))
    // The token is in the fragment, which reaches neither a server's logs nor the analytics.
    send(found.user.email, Mail.reset(locale, "${settings.origin}/reset-password#token=$token"))
    STATUS_TRUE
}

/**
 * POST /api/auth/reset-password: it sets a new password with the token of a mailed link, once, and ends every session of the
 * user. The link reached the address, which confirms it.
 */
internal fun AuthRoutes.resetPassword(request: Request): Response = email(request, "auth.reset-password") {
    val password = text("newPassword")
    if (password == null || passwordProblem(password)) refuse(400, WEAK_PASSWORD)
    Validation().apply { expect(fields, "token", "string") }.answer()
    val query = queryValue(request, "token")
    if (query is JsArray) refuse(400, apiError("[query.token] Invalid input: expected string, received array", "VALIDATION_ERROR"))
    val token = text("token")?.ifEmpty { null } ?: (query as String?)?.ifEmpty { null } ?: refuse(400, INVALID_TOKEN)
    val identifier = RESET_IDENTIFIER + token
    val userId = rows.findVerificationUntil(identifier, now) ?: refuse(400, INVALID_TOKEN)
    val user = rows.findUser(userId) ?: refuse(400, USER_NOT_FOUND)
    if (!db.resetPassword(identifier, userId, Password.hash(password))) refuse(400, INVALID_TOKEN)
    db.confirmUser(userId)
    // Its owner may sign in at once after failed attempts.
    db.clearHits(EmailLimits.loginFailEmail(user.email).key)
    STATUS_TRUE
}

/**
 * POST /api/auth/change-password, for who is signed in with this login. The other sessions always end, whatever the request
 * says, and this browser gets a new one. A wrong password counts as a failed login.
 */
internal fun AuthRoutes.changePassword(request: Request): Response = email(request, "auth.change-password") {
    val next = text("newPassword")
    if (next == null || passwordProblem(next)) refuse(400, WEAK_PASSWORD)
    val current = text("currentPassword") ?: refuse(400, INVALID_PASSWORD)
    val user = sessionUser() ?: refuse(401, UNAUTHORIZED)
    val mine = isEmailAccount(user.id)
    if (mine && !mayTry(user.email)) refuse(400, INVALID_PASSWORD)
    if (passwordTooLong(current)) refuse(400, PASSWORD_TOO_LONG)
    val hash = db.passwordHash(user.id)
    if (hash == null || !mine) refuse(400, CREDENTIAL_ACCOUNT_NOT_FOUND) // No account of another login has a password.
    val made = Password.hash(next)
    if (!Password.verify(hash, current)) refuse(400, INVALID_PASSWORD)
    val started = db.changePassword(user.id, made, now.plus(EMAIL_SESSION), sessionAddress(request, settings), request.header("User-Agent") ?: "")
    setSessionCookies(request, answer, settings, CachePayload(started, user), now)
    forgive(user.email)
    // Not the token of the new session, which only its HttpOnly cookie holds.
    STATUS_TRUE
}

/**
 * The user the request is signed in as, read from the session's row (getSessionFromCtx with disableCookieCache). As there it
 * sets the cookies get-session would: a session that is over is removed from the browser, and one that is not has its cache
 * renewed, twice, as the hook and then the endpoint's own middleware read it. A database that fails reads as signed out.
 */
private fun EmailRequest.sessionUser(): UserRow? {
    val header = request.header("Cookie")
    val cookies = Account.parseCookies(header ?: "")
    val names = AuthCookies.of(settings.secure, settings.cookieCacheSeconds)
    val token = cookies[names.token.name]?.let { Sessions.token(it, settings.secret) } ?: return null
    try {
        val found = rows.findSession(token)
        if (found == null || found.session.expiresAt.isBefore(now)) {
            if (found != null) rows.deleteSession(token)
            for (cookie in listOf(names.token, names.data, names.dontRemember)) answer.expire(cookie)
            return null
        }
        val dontRemember = cookies[names.dontRemember.name]?.let { Sessions.token(it, settings.secret) } != null
        if (!dontRemember && !queryFlag(request, "disableRefresh")) {
            val cache = CookieCache.encode(CachePayload(found.session, found.user), settings.secret, settings.cookieCacheSeconds, now)
            repeat(2) { setCookieCache(answer, header, settings, cache) }
        }
        return found.user
    } catch (error: Exception) {
        routes.report(request, error, operation)
        return null
    }
}
