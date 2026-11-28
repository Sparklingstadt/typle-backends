package typle

import typle.auth.SID_RELOGIN_COOKIE
import typle.auth.codeChallenge
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.JsonWriter
import typle.server.Response
import typle.server.Sessions
import java.net.URI
import java.net.URLDecoder
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// server/internal/web/auth_social_test.go: POST /api/auth/sign-in/social, the start of a GitHub or Sparklingstadt ID
// login.

/** A database that keeps the verification rows a login start makes. */
class VerificationStore : RowStore() {
    data class Row(val identifier: String, val value: String, val expiresAt: Instant)

    val rows = ArrayList<Row>()
    var createError: Exception? = null

    override fun createVerification(identifier: String, value: String, expiresAt: Instant) {
        createError?.let { throw it }
        rows += Row(identifier, value, expiresAt)
    }
}

private const val STATE_COOKIE = "better-auth.state"
private const val GITHUB_ID = "github-client"
private const val NOT_FOUND = """{"message":"Provider not found","code":"PROVIDER_NOT_FOUND"}"""
private val withGitHub = mapOf("AUTH_GITHUB_ID" to GITHUB_ID, "AUTH_GITHUB_SECRET" to "github-secret")

private fun withSid(server: FakeServer) = mapOf("AUTH_SID_ISSUER" to server.base, "AUTH_SID_ID" to "sid-client", "AUTH_SID_SECRET" to "sid-secret")

private fun AuthHarness.socialLogin(body: String, headers: Map<String, String?> = emptyMap()) = post("sign-in/social", "application/json", body, headers)

/** A query as URLSearchParams reads it: the first value of each name. */
private fun queryOf(url: String): Map<String, String> {
    val query = URI(url).rawQuery ?: return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val name = URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8)
        out.putIfAbsent(name, URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8))
    }
    return out
}

/** What a login that went to its provider answers: the provider's URL, its query and the state the verification row holds. */
private class Started(val url: String, val query: Map<String, String>, val data: JsObject) {
    val endpoint: String get() = url.substringBefore('?')
}

/**
 * Checks the answer of a login that went to its provider: { url, redirect: true } with Location, one verification row of
 * the state that ends in 10 minutes, the PKCE challenge of its verifier, and the signed state cookie.
 */
private fun startedLogin(response: Response, store: VerificationStore): Started {
    assertEquals(200, response.status, response.text())
    val answer = JsonParser.parse(response.text()) as JsObject
    val url = answer["url"] as String
    assertEquals(JsonWriter.stringify(JsObject().apply { put("url", url); put("redirect", true) }), response.text())
    assertEquals(url, response.header("Location"))
    assertEquals("application/json", response.header("Content-Type"))
    val query = queryOf(url)
    val state = query["state"] ?: ""
    assertEquals(1, store.rows.size, "verification rows = ${store.rows} (state $state)")
    assertEquals("auth-state:$state", store.rows[0].identifier)
    assertEquals(authNow.plus(Duration.ofMinutes(10)), store.rows[0].expiresAt)
    val data = JsonParser.parse(store.rows[0].value) as JsObject
    assertEquals(state, data["oauthState"])
    assertEquals(authNow.plus(Duration.ofMinutes(10)).toEpochMilli().toDouble(), data["expiresAt"])
    val verifier = data["codeVerifier"] as String
    assertEquals(128, verifier.length)
    assertEquals("S256", query["code_challenge_method"])
    assertEquals(codeChallenge(verifier), query["code_challenge"])
    assertEquals(listOf("$STATE_COOKIE=${Sessions.sign(state, testSecret)}; Max-Age=300; Path=/; HttpOnly; SameSite=Lax"), setCookies(response, STATE_COOKIE),
        "all: ${allSetCookies(response)}")
    return Started(url, query, data)
}

/** A Sparklingstadt ID whose discovery document (at the issuer's root) can be broken. */
private fun sidServer() = FakeServer { path, base ->
    if (path != "/.well-known/openid-configuration") Triple(503, null, "")
    else Triple(200, "application/json", """{"issuer":"$base","authorization_endpoint":"$base/authorize","token_endpoint":"$base/token",""" +
        """"jwks_uri":"$base/jwks","id_token_signing_alg_values_supported":["RS256"]}""")
}

/** better-call's 400 for a body its schema refuses. */
private fun validationAnswer(message: String) = JsonWriter.stringify(JsObject().apply { put("message", message); put("code", "VALIDATION_ERROR") })

class AuthSocialTest {
    private val servers = ArrayList<FakeServer>()

    @AfterTest
    fun stop() = servers.forEach { it.stop() }

    @Test
    fun `TestGithubLoginStarts`() {
        val store = VerificationStore()
        val response = AuthHarness(store, env = withGitHub).socialLogin("""{"provider":"github","callbackURL":"/play","errorCallbackURL":"/signin"}""")
        val started = startedLogin(response, store)
        assertEquals("https://github.com/login/oauth/authorize", started.endpoint)
        val query = started.query
        assertEquals("code", query["response_type"])
        assertEquals(GITHUB_ID, query["client_id"])
        assertEquals("$testBase/api/auth/callback/github", query["redirect_uri"])
        assertFalse("scope" in query || "nonce" in query || "prompt" in query, "query = $query")
        assertEquals("/play", started.data["callbackURL"])
        assertEquals("/signin", started.data["errorURL"])
        assertFalse("idTokenNonce" in started.data)
        // The value is JSON.stringify's: the keys in generateState's order.
        assertEquals("""{"callbackURL":"/play","codeVerifier":"${started.data["codeVerifier"]}","errorURL":"/signin","expiresAt":""" +
            """${authNow.plus(Duration.ofMinutes(10)).toEpochMilli()},"oauthState":"${started.data["oauthState"]}"}""", store.rows[0].value)
    }

    // What else the body may ask of the authorization URL (scopes, loginHint, additionalParams), the redirect it may turn
    // off, and the callbackURL that defaults to AUTH_URL.
    @Test
    fun `TestGithubLoginTakesTheBodysParameters`() {
        var store = VerificationStore()
        var response = AuthHarness(store, env = withGitHub).socialLogin("""{"provider":"github","scopes":["read:user"],"loginHint":"alice",""" +
            """"additionalParams":{"allow_signup":"false"},"newUserCallbackURL":"/welcome","requestSignUp":true,"additionalData":{"from":"menu"}}""")
        val started = startedLogin(response, store)
        assertEquals("read:user", started.query["scope"])
        assertEquals("alice", started.query["login_hint"])
        assertEquals("false", started.query["allow_signup"])
        assertEquals(testBase, started.data["callbackURL"])
        assertEquals("/welcome", started.data["newUserURL"])
        assertEquals(true, started.data["requestSignUp"])
        assertTrue(store.rows[0].value.startsWith("""{"from":"menu","callbackURL":"http://localhost:3000","""), store.rows[0].value)

        store = VerificationStore()
        response = AuthHarness(store, env = withGitHub).socialLogin("""{"provider":"github","disableRedirect":true}""")
        assertEquals(200, response.status, response.text())
        assertTrue(response.text().endsWith("\",\"redirect\":false}"), response.text())
        assertEquals(null, response.header("Location"))
        assertEquals(1, store.rows.size)
    }

    // Better Auth over Go: generateState writes errorURL and newUserURL as the body has them, an empty one too; an empty
    // callbackURL is AUTH_URL (`c.body?.callbackURL || baseURL`).
    @Test
    fun `empty redirects of the body are kept in the state as Better Auth keeps them`() {
        val store = VerificationStore()
        val response = AuthHarness(store, env = withGitHub).socialLogin("""{"provider":"github","callbackURL":"","errorCallbackURL":"","newUserCallbackURL":""}""")
        val data = startedLogin(response, store).data
        assertEquals(testBase, data["callbackURL"])
        assertEquals("", data["errorURL"])
        assertEquals("", data["newUserURL"])
    }

    // Better Auth over Go: additionalData is JSON.parse'd and written again by JSON.stringify, so its numbers and escapes
    // are written as JavaScript writes them (Go keeps them as the body wrote them), index keys first.
    @Test
    fun `additionalData is written as JSON_stringify writes it`() {
        val store = VerificationStore()
        val response = AuthHarness(store, env = withGitHub).socialLogin("""{"provider":"github","additionalData":{"n":1.0,"e":1e2,"s":"é","1":true}}""")
        startedLogin(response, store)
        assertTrue(store.rows[0].value.startsWith("""{"1":true,"n":1,"e":100,"s":"é","callbackURL":"""), store.rows[0].value)
    }

    @Test
    fun `TestSidLoginStartsWithNonceAndAsksForThePasswordAfterASignOut`() {
        val server = sidServer().also { servers += it }

        // A Sparklingstadt ID that cannot be reached is no provider (genericOAuth skips it), and it is asked again next time.
        server.broken.set(true)
        var store = VerificationStore()
        var response = AuthHarness(store, env = withSid(server)).socialLogin("""{"provider":"sid","callbackURL":"/play"}""")
        expectAuthError(response, 404, NOT_FOUND)
        assertTrue(store.rows.isEmpty() && allSetCookies(response).isEmpty(), "rows ${store.rows}, cookies ${allSetCookies(response)}")
        server.broken.set(false)

        response = AuthHarness(store, env = withSid(server)).socialLogin("""{"provider":"sid","callbackURL":"/play","errorCallbackURL":"/signin"}""")
        var started = startedLogin(response, store)
        assertEquals("${server.base}/authorize", started.endpoint)
        assertEquals("sid-client", started.query["client_id"])
        assertEquals("openid email profile", started.query["scope"])
        assertEquals("$testBase/api/auth/callback/sid", started.query["redirect_uri"])
        assertFalse("prompt" in started.query)
        val nonce = started.data["idTokenNonce"] as String
        assertEquals(32, nonce.length)
        assertEquals(nonce, started.query["nonce"])

        // After a sign-out the relogin cookie is there (any value), and the login asks for the password.
        store = VerificationStore()
        response = AuthHarness(store, env = withSid(server)).socialLogin("""{"provider":"sid","callbackURL":"/play"}""", mapOf("Cookie" to "$SID_RELOGIN_COOKIE=1"))
        started = startedLogin(response, store)
        assertEquals("login", started.query["prompt"])
        // GitHub is not asked for it.
        store = VerificationStore()
        response = AuthHarness(store, env = withSid(server) + withGitHub).socialLogin("""{"provider":"github"}""", mapOf("Cookie" to "$SID_RELOGIN_COOKIE=1"))
        assertFalse("prompt" in startedLogin(response, store).query)
    }

    // The relogin hook spreads additionalParams ({...additionalParams, prompt: "login"}) before the schema reads them: a
    // prompt of the body is replaced in its place, and what is no record becomes one.
    @Test
    fun `the relogin hook spreads additionalParams`() {
        val server = sidServer().also { servers += it }
        val relogin = mapOf("Cookie" to "x=1; $SID_RELOGIN_COOKIE=")
        for ((params, query) in listOf(
            """{"prompt":"none","ui":"ja"}""" to "&prompt=login&ui=ja",
            """["a"]""" to "&0=a&prompt=login",
            "null" to "&prompt=login",
        )) {
            val store = VerificationStore()
            val response = AuthHarness(store, env = withSid(server)).socialLogin("""{"provider":"sid","additionalParams":$params}""", relogin)
            val url = startedLogin(response, store).url
            assertTrue(url.endsWith(query), "$params: $url")
        }
        // Without the cookie the same array is no record.
        val response = AuthHarness(VerificationStore(), env = withSid(server)).socialLogin("""{"provider":"sid","additionalParams":["a"]}""")
        expectAuthError(response, 400, validationAnswer("[body.additionalParams] Invalid input: expected record, received array"))
    }

    // originCheckMiddleware: callbackURL (of the body, or else of the query), redirectTo, errorCallbackURL and
    // newUserCallbackURL must be a safe path of this site or a URL at AUTH_URL's origin.
    @Test
    fun `TestLoginMayOnlyComeBackToThisSite`() {
        val untrusted = """{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}"""
        for ((case, answer) in listOf(
            ("""{"provider":"github","callbackURL":"https://evil.example/"}""" to "") to (403 to untrusted),
            ("""{"provider":"github","callbackURL":"//evil.example"}""" to "") to (403 to untrusted),
            ("""{"provider":"github","callbackURL":"/\\evil.example"}""" to "") to (403 to untrusted),
            ("""{"provider":"github","callbackURL":"/%2F/evil.example"}""" to "") to (403 to untrusted),
            ("""{"provider":"github","callbackURL":"javascript:alert(1)"}""" to "") to (403 to untrusted),
            ("""{"provider":"github"}""" to "?callbackURL=https%3A%2F%2Fevil.example") to (403 to untrusted),
            ("""{"provider":"github","errorCallbackURL":"https://evil.example"}""" to "") to (403 to """{"message":"Invalid errorCallbackURL","code":"INVALID_ERROR_CALLBACK_URL"}"""),
            ("""{"provider":"github","newUserCallbackURL":"https://evil.example"}""" to "") to (403 to """{"message":"Invalid newUserCallbackURL","code":"INVALID_NEW_USER_CALLBACK_URL"}"""),
            ("""{"provider":"github","redirectTo":"https://evil.example"}""" to "") to (403 to """{"message":"Invalid redirectURL","code":"INVALID_REDIRECT_URL"}"""),
            ("""{"provider":"github","callbackURL":5}""" to "") to (400 to """{"message":"Invalid callbackURL: expected a string"}"""),
            ("""{"provider":"github"}""" to "?callbackURL=/a&callbackURL=/b") to (400 to """{"message":"Invalid callbackURL: expected a string"}"""),
            // The first that fails is answered: callbackURL before errorCallbackURL.
            ("""{"provider":"github","errorCallbackURL":"https://evil.example","callbackURL":"https://evil.example"}""" to "") to (403 to untrusted),
            // The URLs are looked at before the idToken is refused.
            ("""{"provider":"github","callbackURL":"https://evil.example","idToken":{"token":"x"}}""" to "") to (403 to untrusted),
        )) {
            val store = VerificationStore()
            val response = AuthHarness(store, env = withGitHub).post("sign-in/social" + case.second, "application/json", case.first)
            assertEquals(answer, response.status to response.text(), "${case.first} ${case.second}")
            assertTrue(store.rows.isEmpty())
        }
        for (back in listOf("/play", "$testBase/play", "http://LOCALHOST:3000/x", "/play?x=//evil.example#y")) {
            val store = VerificationStore()
            val body = JsonWriter.stringify(JsObject().apply { put("provider", "github"); put("callbackURL", back); put("errorCallbackURL", "/signin") })
            val response = AuthHarness(store, env = withGitHub).socialLogin(body)
            assertEquals(back, startedLogin(response, store).data["callbackURL"])
        }
    }

    @Test
    fun `TestLoginWithAnIDTokenIsRefused`() {
        for (body in listOf("""{"provider":"github","idToken":{"token":"x"}}""", """{"provider":"google","idToken":null}""", """{"provider":5,"idToken":1}""")) {
            val store = VerificationStore()
            expectAuthError(AuthHarness(store, env = withGitHub).socialLogin(body), 400, """{"message":"A login starts at the provider"}""")
            assertTrue(store.rows.isEmpty())
        }
    }

    @Test
    fun `TestUnknownProviderIsNotFound`() {
        expectAuthError(AuthHarness(VerificationStore(), env = withGitHub).socialLogin("""{"provider":"google"}"""), 404, NOT_FOUND)
        // A provider that is not configured is none.
        expectAuthError(AuthHarness(VerificationStore()).socialLogin("""{"provider":"github"}"""), 404, NOT_FOUND)
        expectAuthError(AuthHarness(VerificationStore(), env = withGitHub).socialLogin("""{"provider":"sid"}"""), 404, NOT_FOUND)
    }

    // The body is checked as socialSignInBodySchema checks it (zod's messages, as better-call joins them), after the URLs.
    @Test
    fun `TestSocialLoginBodyIsValidated`() {
        for ((body, message) in mapOf(
            "" to "[body] Invalid input: expected object, received undefined",
            "[]" to "[body] Invalid input: expected object, received array",
            "\"github\"" to "[body] Invalid input: expected object, received string",
            "null" to "[body] Invalid input: expected object, received null",
            "{}" to "[body.provider] Invalid input",
            """{"provider":true}""" to "[body.provider] Invalid input",
            """{"provider":"github","callbackURL":0}""" to "[body.callbackURL] Invalid input: expected string, received number",
            """{"provider":"github","disableRedirect":"x","scopes":[1,"a",{}],"loginHint":3}""" to "[body.disableRedirect] Invalid input: expected boolean, received string; " +
                "[body.scopes.0] Invalid input: expected string, received number; [body.scopes.2] Invalid input: expected string, received object; " +
                "[body.loginHint] Invalid input: expected string, received number",
            """{"requestSignUp":1,"newUserCallbackURL":false,"errorCallbackURL":null}""" to "[body.newUserCallbackURL] Invalid input: expected string, received boolean; " +
                "[body.errorCallbackURL] Invalid input: expected string, received null; [body.provider] Invalid input; " +
                "[body.requestSignUp] Invalid input: expected boolean, received number",
            """{"provider":"github","scopes":"a"}""" to "[body.scopes] Invalid input: expected array, received string",
            """{"provider":"github","additionalParams":{"b":"1","a":2}}""" to "[body.additionalParams.a] Invalid input: expected string, received number",
            """{"provider":"github","additionalParams":[]}""" to "[body.additionalParams] Invalid input: expected record, received array",
            """{"provider":"github","additionalParams":{"state":"x"}}""" to "[body.additionalParams] additionalParams cannot include reserved OAuth parameters: " +
                "state, client_id, redirect_uri, response_type, code_challenge, code_challenge_method, nonce, scope",
            """{"provider":"github","additionalData":"x"}""" to "[body.additionalData] Invalid input: expected record, received string",
        )) {
            val store = VerificationStore()
            // No body at all: better-call reads it as undefined.
            val response = AuthHarness(store, env = withGitHub).post("sign-in/social", if (body.isEmpty()) "" else "application/json", body)
            assertEquals(400 to validationAnswer(message), response.status to response.text(), body)
            assertTrue(store.rows.isEmpty())
        }
    }

    @Test
    fun `TestSocialLoginFailures`() {
        // The verification row cannot be made: generateState does not await generateGenericState, so the database's error
        // is no APIError and better-call answers 500 without a body, its headers (the state cookie) dropped.
        val store = VerificationStore().apply { createError = IllegalStateException("database down") }
        val h = AuthHarness(store, env = withGitHub)
        var response = h.socialLogin("""{"provider":"github","callbackURL":"/play"}""")
        assertEquals(500 to "", response.status to response.text())
        assertEquals(null, response.header("Location"))
        assertEquals(emptyList(), allSetCookies(response))
        assertEquals(listOf("auth.sign-in.social"), h.reports)
        // Without a database Better Auth does not start.
        response = AuthHarness(null, env = withGitHub).socialLogin("""{"provider":"github"}""")
        assertEquals(500 to "", response.status to response.text())
        // Another origin, with a cookie: validateOrigin, after the body is read.
        val evil = mapOf("Origin" to "https://evil.example", "Cookie" to "x=y")
        expectAuthError(AuthHarness(VerificationStore(), env = withGitHub).socialLogin("""{"provider":"github"}""", evil), 403,
            """{"message":"Invalid origin","code":"INVALID_ORIGIN"}""")
        expectAuthError(AuthHarness(VerificationStore(), env = withGitHub).socialLogin("{", evil), 400,
            """{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}""")
    }

    // better-call's getBody (TestAuthPostsReadTheirBodyAsBetterCallDoes, sign-in/social): another Content-Type is 415, a
    // body without one is 415 unless it is empty, and JSON that does not parse is 400. Then originCheckMiddleware looks at
    // callbackURL.
    @Test
    fun `TestAuthPostsReadTheirBodyAsBetterCallDoes (sign-in social)`() {
        for ((case, answer) in listOf(
            ("application/x-www-form-urlencoded" to "provider=github") to (415 to """{"message":"Content-Type \"application/x-www-form-urlencoded\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}"""),
            ("Text/Plain; charset=utf-8" to "{}") to (415 to """{"message":"Content-Type \"Text/Plain; charset=utf-8\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}"""),
            ("" to "{}") to (415 to """{"message":"Content-Type is required. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}"""),
            ("application/json" to "{") to (400 to """{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}"""),
            ("application/json" to "") to (400 to """{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}"""),
            ("application/json; charset=utf-8" to """{"provider":"github"} x""") to (400 to """{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}"""),
            ("application/json" to """{"provider":"github","callbackURL":"https://evil.example"}""") to (403 to """{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}"""),
        )) {
            val store = VerificationStore()
            val response = AuthHarness(store, env = withGitHub).post("sign-in/social", case.first, case.second)
            assertEquals(answer, response.status to response.text(), "${case.first} ${case.second}")
            assertTrue(store.rows.isEmpty() && allSetCookies(response).isEmpty())
        }
    }

    // Over HTTPS the state cookie has the __Secure- prefix.
    @Test
    fun `the state cookie over HTTPS is secure`() {
        val store = VerificationStore()
        val response = AuthHarness(store, base = "https://typle.example", env = withGitHub)
            .socialLogin("""{"provider":"github"}""", mapOf("Origin" to "https://typle.example"))
        assertEquals(200, response.status, response.text())
        val cookies = setCookies(response, "__Secure-$STATE_COOKIE")
        assertTrue(cookies.size == 1 && cookies[0].endsWith("; Max-Age=300; Path=/; HttpOnly; Secure; SameSite=Lax"), "$cookies")
        assertEquals("https://typle.example/api/auth/callback/github", queryOf(response.header("Location")!!)["redirect_uri"])
    }
}
