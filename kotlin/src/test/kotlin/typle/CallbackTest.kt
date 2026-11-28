package typle

import typle.auth.Github
import typle.auth.GithubNoAccountId
import typle.auth.GithubProfileThrows
import typle.auth.Sid
import typle.auth.SidRefused
import typle.auth.StateSecurityMismatch
import typle.auth.appendQueryParams
import typle.auth.parseStateData
import typle.auth.tokenScope
import typle.lib.JsObject
import typle.lib.JsonParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

// server/internal/auth/callback_test.go, github_test.go and sid_test.go: the pure parts of the login callbacks.

class CallbackTest {
    // The verification row's value read back as stateDataSchema of better-auth/dist/state.mjs reads it, and checked
    // against the state of the callback.
    @Test
    fun `TestParseStateData`() {
        val data = parseStateData("""{"from":"menu","callbackURL":"/play","codeVerifier":"v","errorURL":"/signin","newUserURL":"/new",""" +
            """"expiresAt":1764331200000.5,"requestSignUp":true,"idTokenNonce":"n","oauthState":"s"}""", "s")
        assertEquals(listOf("/play", "v", "/signin", "/new", "n", "s"),
            listOf(data.callbackURL, data.codeVerifier, data.errorURL, data.newUserURL, data.idTokenNonce, data.oauthState))
        assertEquals(1764331200000L, data.expiresAt)
        assertEquals(true, data.requestSignUp)
        // Without an oauthState the state is not compared.
        parseStateData("""{"callbackURL":"/","codeVerifier":"v","expiresAt":1}""", "s")
        // Another state: state_security_mismatch, with the data (its errorURL) read.
        val mismatch = assertFailsWith<StateSecurityMismatch> {
            parseStateData("""{"callbackURL":"/","codeVerifier":"v","errorURL":"/e","expiresAt":1,"oauthState":"t"}""", "s")
        }
        assertEquals("/e", mismatch.data.errorURL)
        for (value in listOf(
            "not json", "[]", "null",
            """{"codeVerifier":"v","expiresAt":1}""",
            """{"callbackURL":"/","expiresAt":1}""",
            """{"callbackURL":"/","codeVerifier":"v"}""",
            """{"callbackURL":"/","codeVerifier":"v","expiresAt":"1"}""",
            """{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"errorURL":null}""",
            """{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"requestSignUp":"yes"}""",
            """{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"idTokenNonce":5}""",
            """{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"oauthState":5}""",
            """{"callbackURL":5,"codeVerifier":"v","expiresAt":1}""",
            """{"callbackURL":"/","codeVerifier":"v","expiresAt":1e999}""",
        )) {
            assertFailsWith<IllegalArgumentException>(value) { parseStateData(value, "s") }
        }
    }

    // appendQueryParams of @better-auth/core/utils/url, as redirectOnError adds ?error= to the error page's URL.
    @Test
    fun `TestAppendQueryParams`() {
        for ((input, want) in mapOf(
            "/signin" to "/signin?error=state_mismatch",
            "/signin?from=menu" to "/signin?from=menu&error=state_mismatch",
            "/signin?from=menu&" to "/signin?from=menu&error=state_mismatch",
            "http://localhost:3000/signin" to "http://localhost:3000/signin?error=state_mismatch",
            "http://localhost:3000" to "http://localhost:3000/?error=state_mismatch",
            "http://LOCALHOST:3000/a/../b#x" to "http://localhost:3000/b?error=state_mismatch#x",
            "/a/./b/../c" to "/a/c?error=state_mismatch",
            // Beyond Go's cases: a default port, a backslash of the path, a ".." past the root.
            "HTTPS://Typle.Example:443/a\\b" to "https://typle.example/a/b?error=state_mismatch",
            "/../x" to "/x?error=state_mismatch",
        )) {
            assertEquals(want, appendQueryParams(input, listOf("error" to "state_mismatch")), input)
        }
        assertEquals("/signin?error=access_denied&error_description=The+user+said+no+%26+left",
            appendQueryParams("/signin", listOf("error" to "access_denied", "error_description" to "The user said no & left")))
        for (input in listOf("//evil.example", "/\\evil.example", "not a url", "", "http://:80/")) {
            assertFailsWith<IllegalArgumentException>(input) { appendQueryParams(input, listOf("error" to "x")) }
        }
    }

    // parseScopeField: the scopes of a token answer, joined by commas for the account row.
    @Test
    fun `tokenScope joins the granted scopes`() {
        for ((answer, want) in mapOf(
            """{"scope":"openid  email\tprofile"}""" to "openid,email,profile",
            """{"scope":[" read:user ","",5,"repo"]}""" to "read:user,repo",
            """{"scope":""}""" to "",
            """{"scope":5}""" to "",
            "{}" to "",
        )) {
            assertEquals(want, tokenScope(JsonParser.parse(answer) as JsObject), answer)
        }
    }

    // githubUser of src/server/authUser.ts, with the profile read as GitHub's /user answers it.
    @Test
    fun `TestGithubUser`() {
        for ((body, want) in mapOf(
            """{"id":42,"login":"ann","name":"  Ann Lee ","avatar_url":"https://a/1"}""" to Triple("github:42", "Ann Lee", "https://a/1"),
            """{"id":42,"login":" ann ","name":"   ","avatar_url":"https://a/1"}""" to Triple("github:42", "ann", "https://a/1"),
            """{"id":42,"login":"ann","name":null,"avatar_url":"https://a/1"}""" to Triple("github:42", "ann", "https://a/1"),
            """{"id":42,"login":"ann"}""" to Triple("github:42", "ann", ""),
            """{"id":"7","login":"ann","avatar_url":"x"}""" to Triple("github:7", "ann", "x"),
        )) {
            assertEquals(want, Github.user(Github.decodeProfile(body)), body)
        }
        val profile = Github.decodeProfile("""{"id":42,"login":"ann"}""")
        assertEquals("42", profile.accountId)
        assertNull(profile.avatarUrl)

        // String(profile.id) is the account ID, whatever the id is.
        for ((body, want) in mapOf(
            """{"id":4.2e1,"login":"a"}""" to "42", """{"id":true,"login":"a"}""" to "true",
            """{"id":{},"login":"a"}""" to "[object Object]", """{"id":[1,null,"x"],"login":"a"}""" to "1,,x", """{"id":1e21,"login":"a"}""" to "1e+21",
            """{"id":1.5e-7,"login":"a"}""" to "1.5e-7", """{"id":0.000001,"login":"a"}""" to "0.000001",
        )) {
            assertEquals(want, Github.decodeProfile(body).accountId, body)
        }

        // mapProfileToUser throws where githubUser calls trim on what is no string, as for an answer that is no object:
        // the callback fails (500).
        for (body in listOf("""{"id":42,"name":5,"login":"ann"}""", """{"id":42,"name":""}""", """{"id":42,"login":7}""", "[]", "\"x\"", "null", "<html>")) {
            assertFailsWith<GithubProfileThrows>(body) { Github.decodeProfile(body) }
        }
        // A profile without an id gives no account (unable_to_get_user_info).
        for (body in listOf("""{"login":"ann"}""", """{"id":null,"login":"ann"}""", """{"id":" ","login":"ann"}""")) {
            assertFailsWith<GithubNoAccountId>(body) { Github.decodeProfile(body) }
        }
    }

    // sidUser of src/server/sidLogin.ts.
    @Test
    fun `TestSidUser`() {
        for ((claims, want) in listOf(
            mapOf("sub" to "abc", "email_verified" to true, "name" to " Ann ", "email" to "a@x") to ("sid:abc" to "Ann"),
            mapOf("sub" to "abc", "email_verified" to true, "name" to " ", "email" to "ann@example.test") to ("sid:abc" to "ann"),
            mapOf("sub" to "abc", "email_verified" to true, "name" to 5.0) to ("sid:abc" to ""),
            mapOf("sub" to "a1", "email_verified" to true) to ("sid:a1" to ""),
        )) {
            assertEquals(want, Sid.user(claims), "$claims")
        }
        for (claims in listOf(
            mapOf("sub" to "abc", "email_verified" to false),
            mapOf("sub" to "abc", "email_verified" to "true"),
            mapOf("sub" to "abc"),
            mapOf("sub" to "ABC", "email_verified" to true),
            mapOf("sub" to "a-b", "email_verified" to true),
            mapOf("sub" to "", "email_verified" to true),
            mapOf("sub" to 5.0, "email_verified" to true),
            mapOf("email_verified" to true),
        )) {
            try {
                fail("$claims: Sid.user = ${Sid.user(claims)}")
            } catch (_: SidRefused) {
            }
        }
        // encodeBasicCredentials: each part form-urlencoded before base64.
        assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("a+b%3A:s%2Fc".toByteArray()), Sid.basicCredentials("a b:", "s/c"))
        assertTrue(Sid.basicCredentials("sid-client", "sid-secret").endsWith("c2lkLWNsaWVudDpzaWQtc2VjcmV0"))
    }
}
