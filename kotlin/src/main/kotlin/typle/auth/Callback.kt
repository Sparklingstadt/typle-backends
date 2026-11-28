package typle.auth

import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.isJsSpace
import typle.lib.jsNumber
import typle.lib.jsTrim

// server/internal/auth/callback.go: what the OAuth callback (GET /api/auth/callback/<provider>, callbackOAuth of
// better-auth/dist/api/routes/callback.mjs) needs besides the providers: its error codes, the state read back from its
// verification row, and the error page's URL.

/**
 * The codes a failed callback sends the browser back with (?error=<code>): OAUTH_CALLBACK_ERROR_CODES of
 * better-auth/dist/oauth2/errors.mjs, the state's (parseState of better-auth/dist/oauth2/state.mjs), and those
 * handleOAuthUserInfo returns as text with its spaces made underscores.
 */
object CallbackErrors {
    const val STATE_NOT_FOUND = "state_not_found"
    const val STATE_MISMATCH = "state_mismatch"
    const val INTERNAL_SERVER = "internal_server_error"
    const val INVALID_CALLBACK_REQUEST = "invalid_callback_request"
    const val NO_CODE = "no_code"
    const val PROVIDER_NOT_FOUND = "oauth_provider_not_found"
    const val ISSUER_MISMATCH = "issuer_mismatch"
    const val INVALID_CODE = "invalid_code"
    const val NONCE_BINDING_MISSING = "nonce_binding_missing"
    const val UNABLE_TO_GET_USER_INFO = "unable_to_get_user_info"
    const val NO_CALLBACK_URL = "no_callback_url"

    /** "account not linked". */
    const val ACCOUNT_NOT_LINKED = "account_not_linked"

    /** "unable to link account": an account row of no user. */
    const val UNABLE_TO_LINK_ACCOUNT = "unable_to_link_account"

    /** "unable to create user". */
    const val UNABLE_TO_CREATE_USER = "unable_to_create_user"
}

/**
 * The StateError state_security_mismatch: the row's oauthState is not the callback's state. The callback answers it as
 * state_mismatch, at the state's own errorURL, which is why the data read is carried.
 */
class StateSecurityMismatch(val data: StateData) : Exception("auth: state mismatch: OAuth state parameter does not match stored state")

/**
 * stateDataSchema.parse(JSON.parse(value)) of parseGenericState (better-auth/dist/state.mjs) for a verification row of
 * the state state: callbackURL, codeVerifier and expiresAt (a number) are required, errorURL, newUserURL, oauthState and
 * idTokenNonce are strings when present, requestSignUp a boolean. Members of the request's additionalData are let through
 * (z.looseObject) and not kept; link and serverContext are never written by typle-r. A value that does not parse is an
 * IllegalArgumentException (the callback's internal_server_error); a row whose oauthState is not state is
 * StateSecurityMismatch, with the data read. expiresAt is floored: it is compared with Date.now(), a whole number of
 * milliseconds, so its floor compares the same.
 */
fun parseStateData(value: String, state: String): StateData {
    val parsed = try {
        JsonParser.parse(value)
    } catch (error: Exception) {
        throw IllegalArgumentException("auth: the state is not JSON", error)
    }
    val fields = parsed as? JsObject ?: throw IllegalArgumentException("auth: the state is not a JSON object")
    fun text(name: String, required: Boolean): String? {
        if (!fields.containsKey(name)) {
            if (required) throw IllegalArgumentException("auth: the state has no $name")
            return null
        }
        return fields[name] as? String ?: throw IllegalArgumentException("auth: the state's $name is not a string")
    }
    val callbackURL = text("callbackURL", true)!!
    val codeVerifier = text("codeVerifier", true)!!
    val errorURL = text("errorURL", false)
    val newUserURL = text("newUserURL", false)
    val oauthState = text("oauthState", false)
    val idTokenNonce = text("idTokenNonce", false)
    val expiresAt = fields["expiresAt"] as? Double
    // z.number() refuses what is no finite number (a JSON 1e999 is Infinity).
    if (expiresAt == null || !expiresAt.isFinite()) throw IllegalArgumentException("auth: the state's expiresAt is not a number")
    var requestSignUp: Boolean? = null
    if (fields.containsKey("requestSignUp")) {
        requestSignUp = fields["requestSignUp"] as? Boolean ?: throw IllegalArgumentException("auth: the state's requestSignUp is not a boolean")
    }
    val data = StateData(
        callbackURL = callbackURL, codeVerifier = codeVerifier, errorURL = errorURL, newUserURL = newUserURL,
        expiresAt = Math.floor(expiresAt).toLong(), requestSignUp = requestSignUp, idTokenNonce = idTokenNonce, oauthState = oauthState,
    )
    if (oauthState != null && oauthState != state) throw StateSecurityMismatch(data)
    return data
}

/** URL_REFERENCE_ORIGIN: the origin appendQueryParams resolves a path against. */
private const val URL_REFERENCE = "https://better-auth.invalid"

private val schemePattern = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

/**
 * appendQueryParams of @better-auth/core/utils/url: input (a path of this site, or an absolute URL) with params added to
 * its query after what is there, written as URLSearchParams writes them. An http(s) URL is normalized as the URL parser
 * does for the values a login has (the scheme and host in lower case, a default port dropped, a backslash of the path a
 * slash, an empty path made /, dot segments resolved); what the parser would also percent-encode or map (IDNA, characters
 * of the query) is left as it is, since the error URLs were checked against AUTH_URL's origin when the login started. A
 * path starting // or /\, or a text that is no URL, is an IllegalArgumentException (a TypeError: the callback's 500).
 */
fun appendQueryParams(input: String, params: List<Pair<String, String>>): String {
    val relative = input.startsWith("/")
    require(!input.startsWith("//") && !input.startsWith("/\\")) { "auth: expected an absolute or root-relative URL" }
    val target = if (relative) URL_REFERENCE + input else input
    val hashAt = target.indexOf('#')
    val beforeHash = if (hashAt < 0) target else target.substring(0, hashAt)
    val fragment = if (hashAt < 0) "" else target.substring(hashAt)
    val queryAt = beforeHash.indexOf('?')
    var head = if (queryAt < 0) beforeHash else beforeHash.substring(0, queryAt)
    val query = if (queryAt < 0) "" else beforeHash.substring(queryAt + 1)
    val scheme = schemePattern.find(head)?.value?.dropLast(1)?.lowercase() ?: throw IllegalArgumentException("auth: \"$input\" is no URL")
    if (scheme == "http" || scheme == "https") head = normalizeHttp(scheme, head.substring(scheme.length + 1), input)
    if (relative && !head.startsWith("$URL_REFERENCE/")) throw IllegalArgumentException("auth: expected an absolute or root-relative URL")

    val added = params.joinToString("&") { encodeFormComponent(it.first) + "=" + encodeFormComponent(it.second) }
    if (added.isEmpty()) return input
    val search = when {
        query.isEmpty() -> added
        query.endsWith("&") -> query + added
        else -> "$query&$added"
    }
    val out = "$head?$search$fragment"
    return if (relative) out.removePrefix(URL_REFERENCE) else out
}

/** scheme://authority/path of a special URL (rest is what follows "scheme:"), as the URL parser writes it back. */
private fun normalizeHttp(scheme: String, rest: String, input: String): String {
    // Any number of slashes or backslashes start the authority, which ends at the next one.
    val afterSlashes = rest.trimStart('/', '\\')
    val end = afterSlashes.indexOfAny(charArrayOf('/', '\\')).let { if (it < 0) afterSlashes.length else it }
    val authority = afterSlashes.substring(0, end)
    val path = afterSlashes.substring(end).replace('\\', '/').ifEmpty { "/" }
    val at = authority.lastIndexOf('@')
    val userInfo = if (at < 0) "" else authority.substring(0, at + 1)
    val hostPort = authority.substring(at + 1)
    val portAt = hostPort.lastIndexOf(':').takeIf { it >= 0 && !hostPort.substring(it).contains(']') } ?: -1
    val host = (if (portAt < 0) hostPort else hostPort.substring(0, portAt)).lowercase()
    var port = if (portAt < 0) "" else hostPort.substring(portAt + 1)
    if (host.isEmpty() || port.any { it !in '0'..'9' }) throw IllegalArgumentException("auth: \"$input\" is no URL")
    if (port.isNotEmpty()) {
        val number = port.toBigInteger()
        if (number > 65535.toBigInteger()) throw IllegalArgumentException("auth: \"$input\" is no URL")
        port = number.toString()
        if (scheme == "http" && port == "80" || scheme == "https" && port == "443") port = ""
    }
    return "$scheme://$userInfo$host${if (port.isEmpty()) "" else ":$port"}${removeDotSegments(path)}"
}

/** The URL parser's path: "." and ".." segments resolved (a ".." at the root stays at the root). */
private fun removeDotSegments(path: String): String {
    val segments = path.substring(1).split('/')
    val out = ArrayList<String>()
    for ((i, segment) in segments.withIndex()) {
        val last = i == segments.size - 1
        when (segment.lowercase()) {
            ".", "%2e" -> if (last) out += ""
            "..", ".%2e", "%2e.", "%2e%2e" -> {
                if (out.isNotEmpty()) out.removeAt(out.size - 1)
                if (last) out += ""
            }
            else -> out += segment
        }
    }
    return "/" + out.joinToString("/")
}

/**
 * The scope column of a new account row: tokens.scopes?.join(","), where scopes is parseScopeField of the token answer's
 * scope (an array's strings, trimmed, without empty ones; or a string split at whitespace, without empty ones; none
 * otherwise).
 */
fun tokenScope(answer: JsObject): String = when (val scope = answer["scope"]) {
    is JsArray -> scope.filterIsInstance<String>().map { it.jsTrim() }.filter { it.isNotEmpty() }.joinToString(",")
    is String -> splitJsSpace(scope).joinToString(",")
    else -> ""
}

/** The parts of text between runs of JavaScript white space, without empty ones. */
private fun splitJsSpace(text: String): List<String> {
    val out = ArrayList<String>()
    val part = StringBuilder()
    for (c in text) {
        if (isJsSpace(c)) {
            if (part.isNotEmpty()) out += part.toString()
            part.setLength(0)
        } else {
            part.append(c)
        }
    }
    if (part.isNotEmpty()) out += part.toString()
    return out
}

/** JavaScript's String() of a JSON value (present false: undefined). */
fun jsString(value: Any?, present: Boolean = true): String = when {
    !present -> "undefined"
    value == null -> "null"
    value is String -> value
    value is Boolean -> value.toString()
    value is Double -> jsNumber(value)
    value is JsArray -> value.joinToString(",") { if (it == null) "" else jsString(it) }
    else -> "[object Object]"
}
