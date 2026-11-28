package typle

import typle.auth.AuthorizationRequest
import typle.auth.StateData
import typle.auth.StateRequest
import typle.auth.authorizationUrl
import typle.auth.codeChallenge
import typle.auth.newState
import typle.auth.setCookie
import typle.auth.stateCookie
import typle.auth.stateIdentifier
import typle.lib.JsObject
import typle.lib.JsonParser
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// server/internal/auth/state_test.go and social_test.go: the OAuth state of a login start and the authorization URL.

/** generateRandomString's alphabet (a-z, 0-9, A-Z, - and _). */
private val randomText = Regex("^[a-zA-Z0-9_-]+$")

class StateTest {
    @Test
    fun `TestNewStateIsWhatGenerateStateMakes`() {
        val now = Instant.ofEpochMilli(1_790_000_000_123)
        val (state, data) = newState(StateRequest(callbackURL = "/play", errorURL = "/signin"), now)
        assertTrue(state.length == 32 && randomText.matches(state), "state = $state")
        assertTrue(data.codeVerifier.length == 128 && randomText.matches(data.codeVerifier), "codeVerifier = ${data.codeVerifier}")
        assertEquals("/play", data.callbackURL)
        assertEquals("/signin", data.errorURL)
        assertEquals(state, data.oauthState)
        assertNull(data.idTokenNonce)
        assertEquals(now.toEpochMilli() + 600_000, data.expiresAt)
        assertNotEquals(state, newState(StateRequest(callbackURL = "/play"), now).first, "two states are the same")

        // A provider that binds its ID token to the login (Sparklingstadt ID) gets a nonce of 32 characters.
        val nonce = newState(StateRequest(callbackURL = "/play", nonce = true), now).second.idTokenNonce ?: ""
        assertTrue(nonce.length == 32 && randomText.matches(nonce), "nonce = $nonce")
    }

    // The verification row's value is JSON.stringify({...stateData, oauthState}): the keys in generateState's order, the
    // fields that are undefined left out.
    @Test
    fun `TestStateValueIsWrittenAsBetterAuthWritesIt`() {
        var data = StateData(callbackURL = "/play", codeVerifier = "v", errorURL = "/signin", expiresAt = 1700000600000, idTokenNonce = "n", oauthState = "s")
        assertEquals("""{"callbackURL":"/play","codeVerifier":"v","errorURL":"/signin","expiresAt":1700000600000,"idTokenNonce":"n","oauthState":"s"}""", data.json())

        data = StateData(callbackURL = "http://localhost:3000", codeVerifier = "v", newUserURL = "/new", requestSignUp = true, expiresAt = 1, oauthState = "s")
        assertEquals("""{"callbackURL":"http://localhost:3000","codeVerifier":"v","newUserURL":"/new","expiresAt":1,"requestSignUp":true,"oauthState":"s"}""", data.json())

        // additionalData comes first ({...additionalData, callbackURL, ...}): a key of the state keeps its place with the
        // state's value, and one the state leaves undefined is dropped.
        val extra = JsonParser.parse("""{"foo":1,"callbackURL":"https://evil.example","errorURL":"https://evil.example","bar":{"a":[1]}}""") as JsObject
        data = StateData(callbackURL = "/play", codeVerifier = "v", expiresAt = 1, oauthState = "s", extra = extra)
        assertEquals("""{"foo":1,"callbackURL":"/play","bar":{"a":[1]},"codeVerifier":"v","expiresAt":1,"oauthState":"s"}""", data.json())
        // The additional data itself is not changed.
        assertEquals("https://evil.example", extra["errorURL"])

        // Better Auth over Go: errorURL is c.body?.errorCallbackURL, so an empty one is written as it is (Go leaves it out).
        data = StateData(callbackURL = "/play", codeVerifier = "v", errorURL = "", newUserURL = "", expiresAt = 1, oauthState = "s")
        assertEquals("""{"callbackURL":"/play","codeVerifier":"v","errorURL":"","newUserURL":"","expiresAt":1,"oauthState":"s"}""", data.json())
    }

    @Test
    fun `TestStateIdentifierAndCookie`() {
        assertEquals("auth-state:abc", stateIdentifier("abc"))
        assertEquals("better-auth.state=v; Max-Age=300; Path=/; HttpOnly; SameSite=Lax", setCookie(stateCookie(false), "v"))
        assertEquals("__Secure-better-auth.state=v; Max-Age=300; Path=/; HttpOnly; Secure; SameSite=Lax", setCookie(stateCookie(true), "v"))
    }

    @Test
    fun `TestCodeChallengeIsS256`() {
        // RFC 7636, appendix B.
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", codeChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    // createAuthorizationURL's query: its parameters in its order, as URLSearchParams writes them, after the endpoint's own
    // query less the names it sets.
    @Test
    fun `TestAuthorizationURLIsWhatCreateAuthorizationURLBuilds`() {
        assertEquals(
            "https://github.com/login/oauth/authorize?response_type=code&client_id=client+id&state=st" +
                "&redirect_uri=http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fgithub" +
                "&code_challenge_method=S256&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            authorizationUrl(AuthorizationRequest(
                endpoint = "https://github.com/login/oauth/authorize", clientId = "client id", state = "st",
                redirectUri = "http://localhost:3000/api/auth/callback/github", codeVerifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk",
            )),
        )
        assertEquals(
            "https://id.example/authorize?tenant=a%20b&&response_type=code&client_id=c&state=st&scope=openid+email+profile" +
                "&redirect_uri=http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fsid&login_hint=replaced&nonce=n" +
                "&code_challenge_method=S256&code_challenge=" + codeChallenge("v") + "&x=2&prompt=login&star=*%7E",
            authorizationUrl(AuthorizationRequest(
                endpoint = "https://id.example/authorize?tenant=a%20b&&state=old&x=1", clientId = "c", state = "st",
                scopes = listOf("openid", "email", "profile"), redirectUri = "http://localhost:3000/api/auth/callback/sid",
                loginHint = "a@b", nonce = "n", codeVerifier = "v",
                additionalParams = listOf("x" to "2", "state" to "ignored", "login_hint" to "replaced", "prompt" to "login", "star" to "*~"),
            )),
        )
        // A fragment stays after the query; non-ASCII is percent-encoded as UTF-8.
        assertEquals(
            "https://id.example/a?response_type=code&client_id=%E3%81%82&state=s&redirect_uri=r#f",
            authorizationUrl(AuthorizationRequest(endpoint = "https://id.example/a#f", clientId = "あ", state = "s", redirectUri = "r")),
        )
        assertFailsWith<IllegalArgumentException> { authorizationUrl(AuthorizationRequest(endpoint = "not a url", clientId = "c")) }
    }
}
