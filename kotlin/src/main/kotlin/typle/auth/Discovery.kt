package typle.auth

import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonParser
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// The discovery part of server/internal/auth/oidc.go: Sparklingstadt ID's OpenID Connect discovery document, read as
// genericOAuth reads it (buildProviders and fetchDiscovery of better-auth/dist/plugins/generic-oauth/index.mjs) for
// typle-r's sidProvider (src/server/betterAuth.ts: discoveryUrl from AUTH_SID_ISSUER, requireIdTokenVerification).
//
// Better Auth reads it when the instance starts; a provider whose discovery fails is skipped and tried again by the next
// request that names it (retryDiscovery, with a 10 s timeout), and one that loaded is kept for the instance's life. This
// backend reads it at the first login instead of at its start, so that it starts whether or not the ID server is up, and
// keeps it for the process's life the same way: a failure is not kept.

/**
 * What a login needs of the discovery document. jwksUri is resolved against the document's URL; signingAlgs is
 * id_token_signing_alg_values_supported (an OpenID provider when not empty).
 */
data class SidDiscoveryDocument(
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val userInfoEndpoint: String,
    val jwksUri: String,
    val issuer: String,
    val signingAlgs: List<String>,
)

/** A discovery document genericOAuth would not take, or one that could not be fetched. */
class DiscoveryFailed(message: String, cause: Throwable? = null) : IOException(message, cause)

object SidDiscovery {
    /** DISCOVERY_RETRY_TIMEOUT_MS: a request waits on discovery for at most 10 s. */
    val TIMEOUT: Duration = Duration.ofSeconds(10)

    /** How much of the document is read (1 MiB, as Go's LimitReader): far more than any discovery document. */
    private const val BODY_LIMIT = 1 shl 20

    /** better-fetch's JSON_RE: a media type better-fetch parses as JSON (as it does an answer without one). */
    private val jsonType = Regex("^application/(?:[\\w!#$%&*.^`~-]*\\+)?json$", RegexOption.IGNORE_CASE)

    /** The documents that loaded, by their URL, for the process's life. */
    private val loaded = ConcurrentHashMap<String, SidDiscoveryDocument>()

    /** The client the backend fetches with: redirects followed as fetch follows them, HTTP/1.1. */
    val defaultClient: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.ALWAYS)
        .connectTimeout(TIMEOUT)
        .build()

    /** The discovery document of an issuer: `${AUTH_SID_ISSUER without trailing slashes}/.well-known/openid-configuration`. */
    fun url(issuer: String) = issuer.trimEnd('/') + "/.well-known/openid-configuration"

    /**
     * The discovery document of issuer, fetched with client the first time it loads and then kept. It fails (DiscoveryFailed),
     * and is not kept, when genericOAuth would skip the provider: the document cannot be fetched (an answer that is not
     * 2xx, or none within timeout), is not a JSON object, has an issuer that is no URL, or lacks an authorization
     * endpoint, a token endpoint, an issuer or a jwks_uri (typle-r requires verified ID tokens).
     */
    fun load(issuer: String, client: HttpClient, timeout: Duration = TIMEOUT): SidDiscoveryDocument {
        val at = url(issuer)
        loaded[at]?.let { return it }
        return fetch(at, client, timeout).also { loaded[at] = it }
    }

    private fun fetch(at: String, client: HttpClient, timeout: Duration): SidDiscoveryDocument {
        val request = try {
            HttpRequest.newBuilder(URI(at)).GET().timeout(timeout).build()
        } catch (error: Exception) {
            throw DiscoveryFailed("auth: discovery $at is no URL", error)
        }
        // The whole exchange, the body too, within the timeout.
        val pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .thenApply { response -> response to response.body().use { it.readNBytes(BODY_LIMIT) } }
        val (response, body) = try {
            pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            pending.cancel(true)
            throw DiscoveryFailed("auth: discovery $at did not answer within $timeout", error)
        } catch (error: ExecutionException) {
            throw DiscoveryFailed("auth: discovery $at: ${error.cause}", error.cause)
        }
        if (response.statusCode() !in 200..299) throw DiscoveryFailed("auth: discovery $at answered ${response.statusCode()}")
        response.headers().firstValue("Content-Type").ifPresent { contentType ->
            if (!jsonType.matches(contentType.substringBefore(';'))) throw DiscoveryFailed("auth: discovery $at is $contentType")
        }
        val value = try {
            JsonParser.parse(String(body, Charsets.UTF_8))
        } catch (error: Exception) {
            throw DiscoveryFailed("auth: discovery $at is not JSON", error)
        }
        val document = value as? JsObject ?: JsObject().also { if (value != null) throw DiscoveryFailed("auth: discovery $at is not an object") }
        fun text(name: String): String = when (val v = document[name]) {
            null -> ""
            is String -> v
            else -> throw DiscoveryFailed("auth: discovery $at: $name is not a string")
        }
        val issuer = text("issuer")
        val authorization = text("authorization_endpoint")
        val token = text("token_endpoint")
        val userInfo = text("userinfo_endpoint")
        val jwks = text("jwks_uri")
        val algs = when (val v = document["id_token_signing_alg_values_supported"]) {
            null -> emptyList()
            is JsArray -> v.filterIsInstance<String>()
            else -> throw DiscoveryFailed("auth: discovery $at: id_token_signing_alg_values_supported is not a list")
        }
        if (issuer.isNotEmpty() && !absoluteUrl(issuer)) throw DiscoveryFailed("auth: discovery $at: the issuer \"$issuer\" is no URL")
        if (authorization.isEmpty() || token.isEmpty()) throw DiscoveryFailed("auth: discovery left no usable authorization endpoint or token exchange")
        if (jwks.isEmpty() || issuer.isEmpty()) throw DiscoveryFailed("auth: verified ID tokens need an issuer and a jwks_uri in the discovery document")
        val jwksUri = try {
            URI(at).resolve(jwks).toString()
        } catch (error: Exception) {
            throw DiscoveryFailed("auth: discovery $at: invalid jwks_uri \"$jwks\"", error)
        }
        return SidDiscoveryDocument(authorization, token, userInfo, jwksUri, issuer, algs)
    }

    /** Whether new URL(s) would parse: a scheme and something after it. */
    private fun absoluteUrl(s: String) = Regex("^[A-Za-z][A-Za-z0-9+.-]*:.").containsMatchIn(s)
}
