package typle.auth

import java.security.MessageDigest
import java.util.Base64

// server/internal/auth/social.go: the authorization URL a GitHub or Sparklingstadt ID login goes to, as
// createAuthorizationURL of @better-auth/core/dist/oauth2/create-authorization-url.mjs builds it for the github provider
// (@better-auth/core/dist/social-providers/github.mjs) and for genericOAuth's provider (better-auth/dist/plugins/
// generic-oauth/index.mjs) with typle-r's settings (src/server/betterAuth.ts).

/** The providers' ids, which name their callbacks (/api/auth/callback/<id>). */
const val PROVIDER_GITHUB = "github"

/** SID_PROVIDER_ID of src/server/sidLogin.ts. */
const val PROVIDER_SID = "sid"

/** The Sparklingstadt ID login's scopes (sidProvider in src/server/betterAuth.ts). GitHub has none (disableDefaultScope). */
val SID_SCOPES = listOf("openid", "email", "profile")

/** RESERVED_AUTHORIZATION_PARAMS: names additionalParams may not set. */
val RESERVED_AUTHORIZATION_PARAMS = listOf("state", "client_id", "redirect_uri", "response_type", "code_challenge", "code_challenge_method", "nonce", "scope")

/**
 * The redirect_uri of a provider: `${ctx.context.baseURL}/callback/<id>`, where the context's base URL is AUTH_URL with the
 * base path /api/auth.
 */
fun callbackUrl(baseUrl: String, provider: String) = baseUrl.trimEnd('/') + "/api/auth/callback/" + provider

/** The PKCE S256 challenge of a code verifier (generateCodeChallenge of @better-auth/core/dist/oauth2/utils.mjs): base64url of its SHA-256, without padding. */
fun codeChallenge(verifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)))

/**
 * What createAuthorizationURL is given. Empty fields are not sent; additionalParams are set last, in their order, those of
 * RESERVED_AUTHORIZATION_PARAMS skipped.
 */
data class AuthorizationRequest(
    val endpoint: String,
    val clientId: String,
    val state: String = "",
    val scopes: List<String> = emptyList(),
    val redirectUri: String = "",
    val loginHint: String = "",
    val nonce: String = "",
    val codeVerifier: String = "",
    val additionalParams: List<Pair<String, String>> = emptyList(),
)

/** An absolute URL with a host, as new URL() reads the endpoint: scheme://host... */
private val absoluteWithHost = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/?#]+")

/**
 * createAuthorizationURL: response_type=code, client_id, state, scope (joined by spaces, not sent when there is none),
 * redirect_uri, login_hint, nonce, code_challenge_method=S256 and code_challenge, then the additional parameters, each set
 * as URLSearchParams.set sets it (a name already there keeps its place and takes the new value). They are added to the
 * endpoint's own query as withQueryParams does: its pairs of a name set here are dropped, the rest kept as they were
 * written. An endpoint that is no absolute URL is an IllegalArgumentException (new URL() throws a TypeError).
 */
fun authorizationUrl(r: AuthorizationRequest): String {
    require(absoluteWithHost.containsMatchIn(r.endpoint)) { "auth: the authorization endpoint is not an absolute URL" }
    val params = LinkedHashMap<String, String>()
    params["response_type"] = "code"
    params["client_id"] = r.clientId
    params["state"] = r.state
    if (r.scopes.isNotEmpty()) params["scope"] = r.scopes.joinToString(" ")
    params["redirect_uri"] = r.redirectUri
    if (r.loginHint.isNotEmpty()) params["login_hint"] = r.loginHint
    if (r.nonce.isNotEmpty()) params["nonce"] = r.nonce
    if (r.codeVerifier.isNotEmpty()) {
        params["code_challenge_method"] = "S256"
        params["code_challenge"] = codeChallenge(r.codeVerifier)
    }
    for ((name, value) in r.additionalParams) if (name !in RESERVED_AUTHORIZATION_PARAMS) params[name] = value

    val fragmentAt = r.endpoint.indexOf('#')
    val beforeFragment = if (fragmentAt < 0) r.endpoint else r.endpoint.substring(0, fragmentAt)
    val fragment = if (fragmentAt < 0) "" else r.endpoint.substring(fragmentAt)
    val queryAt = beforeFragment.indexOf('?')
    val base = if (queryAt < 0) beforeFragment else beforeFragment.substring(0, queryAt)
    val kept = ArrayList<String>()
    if (queryAt >= 0 && queryAt + 1 < beforeFragment.length) {
        for (pair in beforeFragment.substring(queryAt + 1).split('&')) {
            if (pair.isEmpty() || decodeFormComponent(pair.substringBefore('=')) !in params) kept += pair
        }
    }
    kept += params.entries.joinToString("&") { encodeFormComponent(it.key) + "=" + encodeFormComponent(it.value) }
    return base + "?" + kept.joinToString("&") + fragment
}

/**
 * The application/x-www-form-urlencoded serializer URLSearchParams writes with: every byte of the UTF-8 but A-Z a-z 0-9
 * * - . _ percent-encoded, and a space written as +.
 */
fun encodeFormComponent(s: String): String {
    val hex = "0123456789ABCDEF"
    val out = StringBuilder()
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xff
        when {
            c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code || c == '*'.code || c == '-'.code || c == '.'.code || c == '_'.code ->
                out.append(c.toChar())
            c == ' '.code -> out.append('+')
            else -> out.append('%').append(hex[c shr 4]).append(hex[c and 15])
        }
    }
    return out.toString()
}
