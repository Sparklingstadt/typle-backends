package typle.auth

import typle.lib.JsObject
import typle.lib.JsonWriter
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant

// server/internal/auth/state.go: the OAuth state of a login that went to its provider, kept as Better Auth 1.7.28 keeps
// it with typle-r's settings (storeStateStrategy "database", the default): generateState of
// better-auth/dist/oauth2/state.mjs and generateGenericState of better-auth/dist/state.mjs.

/** How long a login may take at its provider: the state's expiresAt and its verification row's are 10 minutes after the start (6e5 ms). */
val STATE_LIFETIME: Duration = Duration.ofMinutes(10)

/** The state cookie's maxAge (300). */
private const val STATE_COOKIE_SECONDS = 300

/** generateRandomString's alphabet (createRandomStringGenerator("a-z", "0-9", "A-Z", "-_")): 64 characters. */
private const val RANDOM_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ-_"
private val random = SecureRandom()

/**
 * generateRandomString(size) of better-auth/dist/crypto/random.mjs. 64 divides 256, so one random byte picks one character
 * without bias.
 */
fun randomString(size: Int): String {
    val bytes = ByteArray(size).also(random::nextBytes)
    return String(CharArray(size) { RANDOM_ALPHABET[bytes[it].toInt() and 63] })
}

/** The verification row's identifier of a state: getAuthStateVerificationIdentifier of @better-auth/core/utils/state. */
fun stateIdentifier(state: String) = "auth-state:$state"

/**
 * The cookie that carries the state, signed, for the callback to check it against the query: createAuthCookie("state",
 * { maxAge: 300 }), with typle-r's attributes.
 */
fun stateCookie(secure: Boolean) =
    Cookie((if (secure) "__Secure-" else "") + "better-auth.state", "/", STATE_COOKIE_SECONDS, true, secure, "Lax")

/**
 * The stateData of generateState with the oauthState generateGenericState adds: what the verification row holds, as JSON.
 * A null field is undefined (left out). extra is the body's additionalData, spread before the rest
 * ({...additionalData, callbackURL, ...}). link and serverContext are never set in typle-r (no account linking, no
 * addOAuthServerContext), so they are not here.
 */
data class StateData(
    val callbackURL: String,
    val codeVerifier: String,
    /** c.body?.errorCallbackURL as it is: an empty one is written too (Go leaves it out). */
    val errorURL: String? = null,
    val newUserURL: String? = null,
    val expiresAt: Long,
    val requestSignUp: Boolean? = null,
    val idTokenNonce: String? = null,
    val oauthState: String? = null,
    val extra: JsObject = JsObject(),
) {
    /**
     * JSON.stringify({...additionalData, callbackURL, codeVerifier, errorURL, newUserURL, link, serverContext, expiresAt,
     * requestSignUp, idTokenNonce, oauthState}): a member of additionalData of a state key keeps its place with the state's
     * value, or is dropped when the state's value is undefined; the state's other keys follow in their order.
     */
    fun json(): String {
        val out = JsObject(extra)
        fun put(name: String, value: Any?) {
            if (value == null) out.remove(name) else out[name] = value
        }
        put("callbackURL", callbackURL)
        put("codeVerifier", codeVerifier)
        put("errorURL", errorURL)
        put("newUserURL", newUserURL)
        put("link", null)
        put("serverContext", null)
        put("expiresAt", expiresAt)
        put("requestSignUp", requestSignUp)
        put("idTokenNonce", idTokenNonce)
        put("oauthState", oauthState)
        return JsonWriter.stringify(out)
    }
}

/**
 * What a login start asks of its state: the body's callbackURL (already defaulted to AUTH_URL), errorCallbackURL,
 * newUserCallbackURL, requestSignUp and additionalData, and whether the provider binds its ID token to the login with a
 * nonce (generateIdTokenNonce: Sparklingstadt ID does, GitHub does not).
 */
data class StateRequest(
    val callbackURL: String,
    val errorURL: String? = null,
    val newUserURL: String? = null,
    val requestSignUp: Boolean? = null,
    val additionalData: JsObject = JsObject(),
    val nonce: Boolean = false,
)

/**
 * generateState and generateGenericState less their writes: a state of 32 random characters, a PKCE code verifier of 128,
 * the ID token nonce of 32 when asked, and the state's end 10 minutes from now. The caller stores the data as the
 * verification row stateIdentifier(state) and sets stateCookie to the signed state.
 */
fun newState(request: StateRequest, now: Instant): Pair<String, StateData> {
    val codeVerifier = randomString(128)
    val nonce = if (request.nonce) randomString(32) else null
    val state = randomString(32)
    return state to StateData(
        callbackURL = request.callbackURL, codeVerifier = codeVerifier, errorURL = request.errorURL, newUserURL = request.newUserURL,
        expiresAt = now.plus(STATE_LIFETIME).toEpochMilli(), requestSignUp = request.requestSignUp, idTokenNonce = nonce, oauthState = state,
        extra = request.additionalData,
    )
}
