package typle.server

import typle.auth.Cookie
import typle.auth.PROVIDER_GITHUB
import typle.auth.ProviderFetch
import typle.auth.decodeFormComponent
import typle.auth.expireCookie
import typle.auth.queryValues
import typle.auth.trustedUrl
import typle.auth.urlOrigin
import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.JsonWriter
import typle.lib.jsTrim
import java.net.http.HttpClient
import java.time.Instant

// server/internal/web/auth_body.go, auth_signout.go (validateOrigin) and auth_getsession.go (authAnswer, authReady): the
// /api/auth paths answer as Better Auth 1.7.28 does in typle-r (src/server/betterAuth.ts), whose JSON is JSON.stringify's
// without a newline, as better-call writes it. For a POST, Better Auth's order is: the body (better-call's getBody),
// originCheckMiddleware (better-auth/dist/api/middlewares/origin-check.mjs), the plugins' before hooks, the endpoint's
// body schema, its own middleware, the endpoint.

/** Better Auth's APIError bodies, as { message, code } of BASE_ERROR_CODES (@better-auth/core/error). */
const val FAILED_TO_GET_SESSION = """{"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}"""
const val INVALID_ORIGIN = """{"message":"Invalid origin","code":"INVALID_ORIGIN"}"""
const val MISSING_OR_NULL_ORIGIN = """{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}"""

/** The body of an APIError, { message, code } as JSON.stringify writes it; code is left out when null. */
fun apiError(message: String, code: String?): String =
    JsonWriter.stringify(JsObject().apply { put("message", message); if (code != null) put("code", code) })

/**
 * What an /api/auth endpoint answers besides its status and body: its headers and its Set-Cookie values, in the order it
 * set them. Better Auth keeps them for an endpoint that throws an APIError too.
 */
class AuthAnswer {
    private val headers = ArrayList<Pair<String, String>>()
    private val cookies = ArrayList<String>()

    fun header(name: String, value: String) {
        headers += name to value
    }

    fun set(cookie: String) {
        cookies += cookie
    }

    /** removeSetCookieEntries: drops what was set so far for the cookie named name or for its parts (name.0, ...). */
    fun remove(name: String) {
        cookies.removeAll { it.startsWith("$name=") || it.startsWith("$name.") }
    }

    /** expireCookie: what was set for c goes, and c is removed (empty, Max-Age=0). */
    fun expire(c: Cookie) {
        remove(c.name)
        set(expireCookie(c))
    }

    private fun all(contentType: String?): MutableList<Pair<String, String>> {
        val all = ArrayList<Pair<String, String>>()
        if (contentType != null) all += "Content-Type" to contentType
        all += headers
        for (c in cookies) all += "Set-Cookie" to c
        return all
    }

    /** The answer with this JSON body (application/json, as better-call's ctx.json and toResponse of an APIError write it). */
    fun json(status: Int, body: String) = Response(status, all("application/json"), body.toByteArray(Charsets.UTF_8))

    /** The answer without a body, as better-call answers an error that is no APIError (500). */
    fun empty(status: Int) = Response(status, all(null), ByteArray(0))
}

/** An answer given before the endpoint's own: thrown by the checks, and answered as it is by AuthRoutes.answer. */
class Answered(val response: Response) : RuntimeException(null, null, false, false)

/**
 * A request's body as JSON.parse gives it. defined is false when there was none (undefined); value is then null, as it is
 * for JSON null.
 */
class AuthBody(val defined: Boolean, val value: Any?) {
    /** The body's members when it is a JSON object; none for any other body (body?.x is undefined for them). */
    val fields: JsObject get() = value as? JsObject ?: JsObject()
}

/**
 * The /api/auth endpoints typle-r serves, with the login settings (null when AUTH_URL is no http(s) URL, as
 * readLoginSettings), the rows (null without a database), the clock, and where a failure is told (the operation, such as
 * "auth.get-session"). get-session and sign-out are in AuthSession.kt.
 */
class AuthRoutes(
    internal val settings: LoginSettings?,
    internal val store: AuthStore?,
    internal val now: () -> Instant,
    internal val report: (Request, Throwable, String) -> Unit,
    /** Called once, when the demo login makes the demo user (Config.DemoCreated of Go): the demo account gets its sample. */
    internal val demoCreated: (() -> Unit)? = null,
    /** The client the callback fetches the token and the profile with: it follows no redirect; the tests' fakes are local. */
    internal val providerHttp: HttpClient = ProviderFetch.defaultClient,
    /** The email login (AuthEmail.kt); null while it is off. */
    internal val email: EmailLogin? = null,
) {
    companion object {
        /** How much of a body is read: far more than any login sends. A longer body is a body that cannot be read. */
        const val BODY_LIMIT = 1 shl 20

        private const val FORM = "application/x-www-form-urlencoded"

        /** A form as better-call makes an object of it: the last of a repeated name wins. */
        private fun formFields(data: String) = JsObject().apply {
            for (pair in data.split('&')) {
                if (pair.isNotEmpty()) put(decodeFormComponent(pair.substringBefore('=')), decodeFormComponent(pair.substringAfter('=', "")))
            }
        }

        /** The redirects originCheckMiddleware checks: the body's field, the label of its error and its code. */
        private val redirectChecks = listOf(
            Triple("callbackURL", "callbackURL", "INVALID_CALLBACK_URL"),
            Triple("redirectTo", "redirectURL", "INVALID_REDIRECT_URL"),
            Triple("errorCallbackURL", "errorCallbackURL", "INVALID_ERROR_CALLBACK_URL"),
            Triple("newUserCallbackURL", "newUserCallbackURL", "INVALID_NEW_USER_CALLBACK_URL"),
        )
    }

    /**
     * The answer of an /api/auth path that pathAllowed let through, or null for one not served here (yet), which the
     * caller answers 404 notFound.
     */
    fun answer(request: Request): Response? = try {
        when ("${request.method} ${request.path}") {
            "GET /api/auth/get-session" -> getSession(request)
            "POST /api/auth/sign-out" -> signOut(request)
            "POST /api/auth/sign-in/local" -> localLogin(request)
            "POST /api/auth/sign-in/demo" -> demoLogin(request)
            "POST /api/auth/sign-in/social" -> signInSocial(request)
            "GET /api/auth/callback/github" -> oauthCallback(request, PROVIDER_GITHUB)
            "POST /api/auth/sign-up/email" -> signUpEmail(request)
            "POST /api/auth/sign-in/email" -> signInEmail(request)
            "POST /api/auth/send-verification-email" -> sendVerificationEmail(request)
            "POST /api/auth/confirm-email" -> confirmEmail(request)
            "POST /api/auth/request-password-reset" -> requestPasswordReset(request)
            "POST /api/auth/reset-password" -> resetPassword(request)
            "POST /api/auth/change-password" -> changePassword(request)
            else -> null
        }
    } catch (answered: Answered) {
        answered.response
    }

    /**
     * authReady: the login settings with BETTER_AUTH_SECRET, without which Better Auth does not start (importing
     * src/server/betterAuth.ts throws without the secret or an http(s) AUTH_URL). Otherwise the request is a 500 without a
     * body, as better-call answers an error that is no APIError, with what answer holds.
     */
    internal fun ready(request: Request, answer: AuthAnswer = AuthAnswer()): LoginSettings {
        val settings = settings
        if (settings == null || settings.secret.isEmpty()) {
            val reason = if (settings == null) "AUTH_URL is not an http(s) URL" else "BETTER_AUTH_SECRET is not set"
            report(request, IllegalStateException(reason), "auth.start")
            throw Answered(answer.empty(500))
        }
        return settings
    }

    /**
     * getBody of better-call/dist/utils.mjs, with allowedMediaTypes ["application/json"] as the router of
     * better-auth/dist/api/index.mjs sets it: a Content-Type other than application/json (its media type, in any case) is
     * 415, and so is a body without one unless it is empty (then the body is undefined); JSON that does not parse is 400. A
     * body that cannot be read (or is past BODY_LIMIT) is no APIError: 500 without a body. With form (sign-up/email and
     * sign-in/email) an application/x-www-form-urlencoded body is taken too, as an object of texts.
     */
    internal fun readBody(request: Request, form: Boolean = false): AuthBody {
        val data = try {
            request.body().also { if (it.size > BODY_LIMIT) throw IllegalStateException("auth: request body is too large") }
        } catch (error: Exception) {
            report(request, error, "auth.body")
            throw Answered(AuthAnswer().empty(500))
        }
        val contentType = request.header("Content-Type") ?: ""
        val normalized = contentType.lowercase()
        val mediaType = normalized.split(';')[0].jsTrim()
        if (form && mediaType == FORM) return AuthBody(true, formFields(String(data, Charsets.UTF_8)))
        val allowed = if (form) "$FORM, application/json" else "application/json"
        if (mediaType != "application/json") {
            if (normalized.isEmpty()) {
                if (data.isEmpty()) return AuthBody(false, null)
                throw Answered(AuthAnswer().json(415, apiError("Content-Type is required. Allowed types: $allowed", "UNSUPPORTED_MEDIA_TYPE")))
            }
            throw Answered(AuthAnswer().json(415, apiError("Content-Type \"$contentType\" is not allowed. Allowed types: $allowed", "UNSUPPORTED_MEDIA_TYPE")))
        }
        // request.json(): the bytes as TextDecoder reads UTF-8 (a leading byte order mark dropped), then JSON.parse.
        val text = String(data, Charsets.UTF_8).removePrefix("﻿")
        val value = try {
            JsonParser.parse(text)
        } catch (_: Exception) {
            throw Answered(AuthAnswer().json(400, apiError("Invalid JSON in request body", "BAD_REQUEST")))
        }
        return AuthBody(true, value)
    }

    /** The body of an /api/auth POST, after originCheckMiddleware, as Better Auth's router runs it before any endpoint. */
    internal fun post(request: Request, settings: LoginSettings, form: Boolean = false): AuthBody {
        val body = readBody(request, form)
        checkOrigin(request, settings, force = false)
        checkRedirects(request, settings, body)
        return body
    }

    /**
     * validateOrigin(ctx, forceValidate) with AUTH_URL's origin as the only trusted one. Without force a request without a
     * Cookie header is not checked (it has no login to ride on); force is validateFormCsrf's, for a request that a
     * browser's fetch metadata or Origin says came from a page. The origin is Origin's, or Referer's when there is no
     * Origin; a "null" Origin of a same-origin page (Sec-Fetch-Site) stands for the request's own origin. It must be
     * AUTH_URL's: MISSING_OR_NULL_ORIGIN without one, INVALID_ORIGIN for another.
     */
    internal fun checkOrigin(request: Request, settings: LoginSettings, force: Boolean) {
        if (request.header("Cookie") == null && !force) return
        val origin = request.header("Origin")
        val originHeader = origin?.ifEmpty { null } ?: request.header("Referer")?.ifEmpty { null } ?: ""
        val inferred = if (origin == "null" && request.header("Sec-Fetch-Site") == "same-origin") requestOrigin(request) else null
        val candidate = inferred ?: originHeader
        if (candidate.isEmpty() || candidate == "null") throw Answered(AuthAnswer().json(403, MISSING_OR_NULL_ORIGIN))
        if (!trustedUrl(candidate, settings.origin, allowRelativePaths = false)) throw Answered(AuthAnswer().json(403, INVALID_ORIGIN))
    }

    /**
     * getBaseURL without a configured base, as validateOrigin infers it: the origin of the request's own URL, of its Host,
     * https when a proxy says so (X-Forwarded-Proto), as Next.js builds request.url.
     */
    private fun requestOrigin(request: Request): String? {
        // Better Auth takes getOrigin(request.url); the request's URL is not known here, so it is rebuilt from Host and
        // X-Forwarded-Proto, as Go's checkOrigin does.
        val host = request.header("Host")?.ifEmpty { null } ?: return null
        val scheme = if (request.header("X-Forwarded-Proto") == "https") "https" else "http"
        return urlOrigin("$scheme://$host")
    }

    /**
     * The rest of originCheckMiddleware: body.callbackURL (or, when that is falsy, the query's callbackURL),
     * body.redirectTo, body.errorCallbackURL and body.newUserCallbackURL, each when truthy, must be a string (400
     * otherwise; a query's repeated callbackURL is an array) that isTrustedOrigin accepts with allowRelativePaths (403
     * with its code otherwise), checked in that order.
     */
    private fun checkRedirects(request: Request, settings: LoginSettings, body: AuthBody) {
        val fields = body.fields
        for ((field, label, code) in redirectChecks) {
            var value = fields[field]
            if (field == "callbackURL" && !jsTruthy(value)) value = queryValue(request, "callbackURL")
            if (!jsTruthy(value)) continue
            if (value !is String) throw Answered(AuthAnswer().json(400, apiError("Invalid $label: expected a string", null)))
            if (!trustedUrl(value, settings.origin, allowRelativePaths = true)) throw Answered(AuthAnswer().json(403, apiError("Invalid $label", code)))
        }
    }
}

/** JavaScript's truthiness of a JSON value (null for undefined too). */
fun jsTruthy(value: Any?): Boolean = when (value) {
    null -> false
    is Boolean -> value
    is String -> value.isNotEmpty()
    is Double -> value != 0.0 && !value.isNaN()
    else -> true
}

/**
 * better-call's query[name]: null (undefined) when absent, the string when given once, and an array of them when
 * repeated, read as URLSearchParams reads the query.
 */
fun queryValue(request: Request, name: String): Any? {
    val values = queryValues(request.query, name)
    return when (values.size) {
        0 -> null
        1 -> values[0]
        else -> JsArray().apply { addAll(values) }
    }
}

/**
 * A z.coerce.boolean() query value, as getSessionQuerySchema reads disableCookieCache and disableRefresh: Boolean() of
 * better-call's query value, so true for any text but the empty one ("false" is true), and for a repeated name (an array).
 */
fun queryFlag(request: Request, name: String): Boolean = jsTruthy(queryValue(request, name))

/** The type zod names for a JSON value: undefined (defined false), null, boolean, number, string, array or object. */
fun jsType(value: Any?, defined: Boolean): String = when (value) {
    null -> if (defined) "null" else "undefined"
    is Boolean -> "boolean"
    is Double -> "number"
    is String -> "string"
    is JsArray -> "array"
    else -> "object"
}

/**
 * The issues of a body schema, as better-call's runValidation joins them: "[body.<path>] <message>", separated by "; ",
 * answered as its 400 VALIDATION_ERROR.
 */
class Validation {
    private val issues = ArrayList<String>()

    fun add(path: String, message: String) {
        issues += "[" + (if (path.isEmpty()) "body" else "body.$path") + "] " + message
    }

    /** An optional field against z.string() or z.boolean() (want "string" or "boolean"): absent is fine. */
    fun expect(fields: JsObject, name: String, want: String) {
        if (!fields.containsKey(name)) return
        val got = jsType(fields[name], true)
        if (got != want) add(name, "Invalid input: expected $want, received $got")
    }

    /** The body against z.object(...): undefined is fine only when the object is optional. Whether it is an object. */
    fun expectObject(body: AuthBody, optional: Boolean): Boolean {
        if (!body.defined && optional) return true
        val got = jsType(body.value, body.defined)
        if (got != "object") {
            add("", "Invalid input: expected object, received $got")
            return false
        }
        return true
    }

    /** better-call's 400 for a body its schema refuses, when it does. */
    fun answer() {
        if (issues.isNotEmpty()) throw Answered(AuthAnswer().json(400, apiError(issues.joinToString("; "), "VALIDATION_ERROR")))
    }
}
