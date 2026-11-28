package typle.auth

import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.jsTrim
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// server/internal/auth/github.go and sid.go: the callbacks of the GitHub login, as the github provider of
// @better-auth/core/dist/social-providers/github.mjs answers it with typle-r's settings (src/server/betterAuth.ts:
// disableDefaultScope, overrideUserInfoOnSignIn, and mapProfileToUser from githubUser of src/server/authUser.ts), and of
// the Sparklingstadt ID login, as genericOAuth (better-auth/dist/plugins/generic-oauth/index.mjs) answers it for
// typle-r's sidProvider (pkce, authentication "basic", requireIdTokenVerification, overrideUserInfo, getUserInfo from
// sidAccountInfo of src/server/sidLogin.ts).

/** An answer of a provider as better-fetch reads it: the JSON value (or the text, when it is not JSON) and its status. */
class Fetched(val value: Any?, val status: Int) {
    val ok: Boolean get() = status in 200..299
}

/** A request to a provider that got no answer (none within the timeout, or a redirect it was not to follow). */
class ProviderUnreachable(message: String, cause: Throwable? = null) : IOException(message, cause)

object ProviderFetch {
    /** How long the token exchange and the profile may take: 10 s each. */
    val TIMEOUT: Duration = Duration.ofSeconds(10)

    /** How much of an answer is read: 1 MiB, far more than any token answer, profile or key set. */
    const val BODY_LIMIT = 1 shl 20

    /**
     * The client the callbacks fetch from the providers with: no redirect followed (fetchRefusingRedirects, and jose's
     * fetchJwks with redirect "manual"), HTTP/1.1.
     */
    val defaultClient: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(TIMEOUT)
        .build()

    /** better-fetch's JSON_RE: a media type better-fetch parses as JSON. */
    private val jsonType = Regex("^application/(?:[\\w!#$%&*.^`~-]*\\+)?json$", RegexOption.IGNORE_CASE)

    /** Whether better-fetch parses an answer as JSON: one without a Content-Type, or of a JSON media type. */
    fun parsedAsJson(contentType: String?): Boolean =
        contentType.isNullOrEmpty() || jsonType.matches(contentType.substringBefore(';').trim())

    /** JSON.parse: NotJson when text is not one JSON value. */
    fun decodeJsValue(text: String): Any? = try {
        JsonParser.parse(text)
    } catch (_: Exception) {
        NotJson
    }

    /** What decodeJsValue answers for a text that is not JSON. */
    object NotJson

    /**
     * request, with the whole exchange (the body, read up to BODY_LIMIT, too) within timeout: the status, the
     * Content-Type and the body as UTF-8. A redirect, which client does not follow, is ProviderUnreachable when
     * refuseRedirects, as is no answer.
     */
    fun send(client: HttpClient, request: HttpRequest, timeout: Duration, refuseRedirects: Boolean): Triple<Int, String?, String> {
        val pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .thenApply { response -> response to response.body().use { it.readNBytes(BODY_LIMIT) } }
        val (response, body) = try {
            pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            pending.cancel(true)
            throw ProviderUnreachable("auth: ${request.uri()} did not answer within $timeout", error)
        } catch (error: ExecutionException) {
            throw ProviderUnreachable("auth: ${request.uri()}: ${error.cause}", error.cause)
        }
        if (refuseRedirects && response.statusCode() in setOf(301, 302, 303, 307, 308)) {
            throw ProviderUnreachable("auth: the OAuth endpoint ${request.uri()} returned an HTTP redirect")
        }
        return Triple(response.statusCode(), response.headers().firstValue("Content-Type").orElse(null), String(body, Charsets.UTF_8))
    }

    /**
     * fetchRefusingRedirects (betterFetch with redirect "manual") of a form body to a provider's token endpoint, with
     * Content-Type application/x-www-form-urlencoded, Accept application/json and the extra headers. A redirect, or no
     * answer, is ProviderUnreachable.
     */
    fun postForm(client: HttpClient, endpoint: String, form: String, headers: List<Pair<String, String>> = emptyList(), timeout: Duration = TIMEOUT): Fetched {
        val builder = try {
            HttpRequest.newBuilder(URI(endpoint))
        } catch (error: Exception) {
            throw ProviderUnreachable("auth: $endpoint is no URL", error)
        }
        builder.timeout(timeout).POST(HttpRequest.BodyPublishers.ofString(form))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
        for ((name, value) in headers) builder.header(name, value)
        val (status, contentType, text) = send(client, builder.build(), timeout, refuseRedirects = true)
        var value: Any? = text
        if (parsedAsJson(contentType)) decodeJsValue(text).let { if (it !== NotJson) value = it }
        return Fetched(value, status)
    }
}

/** URLSearchParams.toString of pairs set in order. */
private fun formOf(vararg pairs: Pair<String, String>) = pairs.joinToString("&") { encodeFormComponent(it.first) + "=" + encodeFormComponent(it.second) }

/** authorizationCodeRequest's body: grant_type, code, code_verifier (when there is one) and redirect_uri. */
private fun codeForm(code: String, codeVerifier: String, redirectUri: String, vararg client: Pair<String, String>): String {
    val pairs = ArrayList<Pair<String, String>>()
    pairs += "grant_type" to "authorization_code"
    pairs += "code" to code
    if (codeVerifier.isNotEmpty()) pairs += "code_verifier" to codeVerifier
    pairs += "redirect_uri" to redirectUri
    pairs += client
    return formOf(*pairs.toTypedArray())
}

// --- GitHub ---

/**
 * What a login reads of GitHub's /user answer. accountId is String(profile.id), the account row's account_id; name and
 * avatarUrl are null when the profile has none (a non-string avatar_url is taken as none).
 */
data class GithubProfile(val accountId: String, val login: String, val name: String?, val avatarUrl: String?)

/**
 * A profile githubUser throws on (it calls trim on what is no string): the callback is then answered as better-call answers
 * an error that is no APIError, 500 without a body.
 */
class GithubProfileThrows : Exception("auth: githubUser cannot read this GitHub profile")

/** A profile without an id (resolveOAuthAccountKey: OAUTH_ACCOUNT_SUBJECT_INVALID): unable_to_get_user_info. */
class GithubNoAccountId : Exception("auth: the profile has no account id")

/** A /user request GitHub did not answer with 2xx (getUserInfo returns null): unable_to_get_user_info. */
class GithubNoUser : Exception("auth: GitHub did not answer the profile")

object Github {
    /** GitHub's /user answer (as JSON.parse read it) read as getUserInfo and githubUser do. */
    fun decodeProfile(value: Any?): GithubProfile {
        // profile.login.trim() of what has no login (or profile.email of null) throws.
        val fields = value as? JsObject ?: throw GithubProfileThrows()
        val name: String? = when (val n = fields["name"]) {
            null -> null
            is String -> n
            else -> throw GithubProfileThrows() // profile.name?.trim() of a name that is no string
        }
        val login: String = if (name == null || name.jsTrim().isEmpty()) {
            fields["login"] as? String ?: throw GithubProfileThrows()
        } else {
            fields["login"] as? String ?: ""
        }
        val avatar = fields["avatar_url"] as? String
        val accountId = jsString(fields["id"], fields.containsKey("id"))
        if (accountId.jsTrim().isEmpty() || accountId == "undefined" || accountId == "null") throw GithubNoAccountId()
        return GithubProfile(accountId, login, name, avatar)
    }

    /** decodeProfile of a body as JSON.parse reads it (a text that is not JSON has no login). */
    fun decodeProfile(text: String): GithubProfile = decodeProfile(ProviderFetch.decodeJsValue(text).takeIf { it !== ProviderFetch.NotJson })

    /**
     * githubUser: the user github:<id>, named by the profile's name or, when that is blank, its login (both trimmed),
     * with the profile's picture ("" for none).
     */
    fun user(p: GithubProfile): Triple<String, String, String> {
        val name = if (p.name != null && p.name.jsTrim().isNotEmpty()) p.name.jsTrim() else p.login.jsTrim()
        return Triple("github:" + p.accountId, name, p.avatarUrl ?: "")
    }

    /**
     * The github provider's validateAuthorizationCode: a POST of the code to GitHub's token endpoint
     * (authorizationCodeRequest with client_secret_post: grant_type, code, code_verifier, redirect_uri, client_id,
     * client_secret; Accept: application/json), refusing a redirect. It answers the access token as the profile request
     * sends it (String(access_token)) and the account's scope (tokenScope), and null when the code was not taken (an
     * answer that is not 2xx, is not an object, or has an error; or no answer): invalid_code.
     */
    fun exchangeCode(client: HttpClient, endpoint: String, c: OAuthClient, code: String, codeVerifier: String, redirectUri: String): Pair<String, String>? {
        val fetched = try {
            ProviderFetch.postForm(client, endpoint, codeForm(code, codeVerifier, redirectUri, "client_id" to c.id, "client_secret" to c.secret))
        } catch (_: IOException) {
            return null
        }
        if (!fetched.ok) return null
        return when (val data = fetched.value) {
            is JsObject -> if (data.containsKey("error")) null else jsString(data["access_token"], data.containsKey("access_token")) to tokenScope(data)
            is JsArray -> "undefined" to ""
            // "error" in null, a string, a number or a boolean throws.
            else -> null
        }
    }

    /**
     * The github provider's getUserInfo: GitHub's /user with the access token (User-Agent: better-auth), read by
     * decodeProfile. An answer that is not 2xx is GithubNoUser; no answer at all is ProviderUnreachable, an error
     * betterFetch throws (500). The provider then reads /user/emails, which typle-r does not use (no scope asks for it,
     * and mapProfileToUser replaces the address): it is not asked.
     */
    fun fetchUser(client: HttpClient, endpoint: String, accessToken: String, timeout: Duration = ProviderFetch.TIMEOUT): GithubProfile {
        val request = try {
            HttpRequest.newBuilder(URI(endpoint)).timeout(timeout).GET()
                .header("User-Agent", "better-auth").header("Authorization", "Bearer $accessToken").build()
        } catch (error: Exception) {
            throw ProviderUnreachable("auth: $endpoint is no URL", error)
        }
        val (status, contentType, text) = ProviderFetch.send(client, request, timeout, refuseRedirects = false)
        if (status !in 200..299) throw GithubNoUser()
        if (!ProviderFetch.parsedAsJson(contentType)) throw GithubProfileThrows() // a text profile has no login
        return decodeProfile(text)
    }
}

// --- Sparklingstadt ID ---

/** A Sparklingstadt ID whose claims sidAccountInfo refuses, or whose token endpoint refused the code. */
class SidRefused(message: String) : Exception(message)

object Sid {
    /** SUB of src/server/sidLogin.ts: the form of a sub, as the account ID sid:<sub> takes it. */
    private val sub = Regex("^[a-z0-9]{1,64}$")

    /**
     * sidUser of src/server/sidLogin.ts: the user sid:<sub> of an ID token's claims, named by its name (trimmed) or, when
     * that is blank, by its address before @. An ID whose address is not confirmed (email_verified is not true), or whose
     * sub is not of its form, is refused (SidRefused): sidAccountInfo then gives no user, and the login fails with
     * unable_to_get_user_info.
     */
    fun user(claims: Map<String, Any?>): Pair<String, String> {
        if (claims["email_verified"] != true) throw SidRefused("auth: Sparklingstadt ID: the address is not confirmed")
        val s = claims["sub"] as? String
        if (s == null || !sub.matches(s)) throw SidRefused("auth: Sparklingstadt ID: the sub is not of its form")
        var name = (claims["name"] as? String)?.jsTrim() ?: ""
        if (name.isEmpty()) name = (claims["email"] as? String ?: "").substringBefore('@')
        return "sid:$s" to name
    }

    /**
     * encodeBasicCredentials of @better-auth/core/dist/oauth2/basic-credentials.mjs: the client ID and secret, each
     * form-urlencoded, joined by a colon, in base64.
     */
    fun basicCredentials(id: String, secret: String): String =
        "Basic " + Base64.getEncoder().encodeToString((encodeFormComponent(id) + ":" + encodeFormComponent(secret)).toByteArray(Charsets.UTF_8))

    /**
     * genericOAuth's validateAuthorizationCode: a POST of the code to the token endpoint (authorizationCodeRequest with
     * client_secret_basic: grant_type, code, code_verifier and redirect_uri in the body, the client in an HTTP Basic
     * Authorization header), refusing a redirect. An answer that is not 2xx is SidRefused, none ProviderUnreachable (both
     * invalid_code). It answers the id_token ("" when there is none that is a string: the ID token then gives no user,
     * unable_to_get_user_info) and the account's scope (tokenScope).
     */
    fun exchangeCode(client: HttpClient, endpoint: String, c: SIDConfig, code: String, codeVerifier: String, redirectUri: String): Pair<String, String> {
        val fetched = ProviderFetch.postForm(client, endpoint, codeForm(code, codeVerifier, redirectUri),
            listOf("Authorization" to basicCredentials(c.id, c.secret)))
        if (!fetched.ok) throw SidRefused("auth: the token endpoint refused the code")
        val data = fetched.value as? JsObject ?: return "" to ""
        return (data["id_token"] as? String ?: "") to tokenScope(data)
    }
}
