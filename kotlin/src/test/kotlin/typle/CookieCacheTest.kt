package typle

import typle.auth.AuthCookies
import typle.auth.CachePayload
import typle.auth.CookieCache
import typle.auth.CookieCacheUnreadable
import typle.auth.SessionRow
import typle.auth.UserRow
import typle.auth.expireCookie
import typle.auth.readChunkedCookie
import typle.auth.setCookie
import typle.lib.JsObject
import typle.lib.JsonParser
import java.io.File
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * server/internal/session/cache_test.go: the session_data cookie (Better Auth's compact cookie cache), against
 * server/internal/session/testdata/compact-cache.json, a value Better Auth 1.7.28's own setCookieCache made.
 */
class CookieCacheTest {
    private class Fixture(json: JsObject) {
        val secret = json["secret"] as String
        val now: Instant = Instant.ofEpochMilli((json["now"] as Double).toLong())
        val maxAge = (json["maxAge"] as Double).toInt()
        val value = (json["cookie"] as JsObject)["value"] as String
        private val session = json["session"] as JsObject
        private val user = json["user"] as JsObject

        /** The fixture's input as a CachePayload, with the updatedAt Better Auth gave it (Date.now). */
        val payload = CachePayload(
            session = SessionRow(
                id = session["id"] as String, token = session["token"] as String, userId = session["userId"] as String,
                expiresAt = Instant.parse(session["expiresAt"] as String), createdAt = Instant.parse(session["createdAt"] as String),
                updatedAt = Instant.parse(session["updatedAt"] as String),
                ipAddress = session["ipAddress"] as String?, userAgent = session["userAgent"] as String?,
            ),
            user = UserRow(
                id = user["id"] as String, name = user["name"] as String, email = user["email"] as String,
                emailVerified = user["emailVerified"] as Boolean, image = user["image"] as String?,
                createdAt = Instant.parse(user["createdAt"] as String), updatedAt = Instant.parse(user["updatedAt"] as String),
            ),
            updatedAt = now.toEpochMilli(),
            version = "1",
        )
    }

    private val f = Fixture(JsonParser.parse(File(Fixtures.repository, "server/internal/session/testdata/compact-cache.json").readText()) as JsObject)

    private fun base64Url(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
    private fun fromBase64Url(text: String) = String(Base64.getUrlDecoder().decode(text))

    @Test
    fun `DecodeCacheReadsBetterAuthsValue`() {
        val got = assertNotNull(CookieCache.decode(f.value, f.secret, f.now), "Better Auth's value did not open")
        assertEquals(f.payload, got)
        // Up to its last millisecond, and not after (getSession: expiresAt < now is over).
        val end = f.now.plusSeconds(f.maxAge.toLong())
        assertNotNull(CookieCache.decode(f.value, f.secret, end), "refused at its last millisecond")
        assertNull(CookieCache.decode(f.value, f.secret, end.plusMillis(1)), "opened after its end")
    }

    @Test
    fun `EncodeCacheRoundTrips`() {
        val value = CookieCache.encode(f.payload, f.secret, f.maxAge, f.now)
        assertEquals(f.payload, CookieCache.decode(value, f.secret, f.now))
        // Made from the same rows at the same time, the value is Better Auth's own, byte for byte.
        assertEquals(f.value, value)
        // And its signature checks out as decodeCookieCache checks it: over JSON.stringify({...session, expiresAt}).
        val decoded = fromBase64Url(value)
        val sessionJson = decoded.substring("{\"session\":".length, decoded.indexOf(",\"expiresAt\":"))
        val outer = JsonParser.parse(decoded) as JsObject
        val expiresAt = (outer["expiresAt"] as Double).toLong()
        val signed = sessionJson.removeSuffix("}") + ",\"expiresAt\":$expiresAt}"
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(f.secret.toByteArray(), "HmacSHA256")) }.doFinal(signed.toByteArray())
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(mac), outer["signature"])
        assertEquals(f.now.toEpochMilli() + f.maxAge * 1000L, expiresAt)
    }

    @Test
    fun `DecodeCacheRefuses`() {
        val now = f.now
        val decoded = fromBase64Url(f.value)
        val sig = decoded.indexOf("\"signature\":\"") + "\"signature\":\"".length
        val flipped = StringBuilder(decoded).apply { setCharAt(sig, if (decoded[sig] == 'A') 'B' else 'A') }.toString()
        // A session that ended before now, signed properly.
        val ended = f.payload.copy(session = f.payload.session.copy(expiresAt = now.minusMillis(1)))
        val endedValue = CookieCache.encode(ended, f.secret, 300, now)
        for ((name, case) in mapOf(
            "signature changed" to Triple(base64Url(flipped), f.secret, now),
            "other secret" to Triple(f.value, "another secret", now),
            "empty secret" to Triple(f.value, "", now),
            "cache ended" to Triple(f.value, f.secret, now.plusSeconds(f.maxAge + 1L)),
            "session ended" to Triple(endedValue, f.secret, now),
            "not JSON" to Triple(base64Url("not json"), f.secret, now),
            "empty" to Triple("", f.secret, now),
            "no signature" to Triple(base64Url(decoded.replaceFirst("\"signature\"", "\"signatur\"")), f.secret, now),
        )) {
            assertNull(CookieCache.decode(case.first, case.second, case.third), "$name: opened")
        }
        // A value that is not base64 is not merely refused: base64Url.decode throws, and getSession with it (Better Auth).
        assertFailsWith<CookieCacheUnreadable>("not base64") { CookieCache.decode("!!!" + f.value, f.secret, now) }
    }

    @Test
    fun `Cookies`() {
        var cookies = AuthCookies.of(false, 3)
        assertEquals("better-auth.session_token", cookies.token.name)
        assertEquals(2592000, cookies.token.maxAge)
        assertEquals("better-auth.session_data", cookies.data.name)
        assertEquals(3, cookies.data.maxAge)
        assertEquals("better-auth.dont_remember", cookies.dontRemember.name)
        assertNull(cookies.dontRemember.maxAge)
        for (c in listOf(cookies.token, cookies.data, cookies.dontRemember)) {
            assertTrue(c.path == "/" && c.httpOnly && c.sameSite == "Lax" && !c.secure, "$c")
        }
        assertEquals("better-auth.session_data=abc; Max-Age=3; Path=/; HttpOnly; SameSite=Lax", setCookie(cookies.data, "abc"))
        assertEquals("better-auth.dont_remember=v; Path=/; HttpOnly; SameSite=Lax", setCookie(cookies.dontRemember, "v"))
        assertEquals("better-auth.session_data=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", expireCookie(cookies.data))

        cookies = AuthCookies.of(true, 300)
        assertEquals("__Secure-better-auth.session_token", cookies.token.name)
        assertEquals("__Secure-better-auth.session_data", cookies.data.name)
        assertEquals("__Secure-better-auth.dont_remember", cookies.dontRemember.name)
        assertEquals(300, cookies.data.maxAge)
        for (c in listOf(cookies.token, cookies.data, cookies.dontRemember)) assertTrue(c.secure, "${c.name} without Secure")
        assertEquals("__Secure-better-auth.session_token=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax", expireCookie(cookies.token))
    }

    // Where Better Auth 1.7.28 reads differently from the Go port (checked against decodeCookieCache itself).

    /** A cache of payload made at now, as Better Auth would make it but with the rows as given. */
    private fun valueOf(user: UserRow) = CookieCache.encode(f.payload.copy(user = user), f.secret, 300, f.now)

    @Test
    fun `the payload is read as Better Auth reads it, ISO dates revived and the email lower-cased`() {
        // userSchema lower-cases the email (z.string().transform).
        assertEquals("a@b.c", CookieCache.decode(valueOf(f.payload.user.copy(email = "A@B.c")), f.secret, f.now)?.user?.email)
        // safeJSONParse revives every string that looks like an ISO date: a name that does is a Date, not a string
        // (refused by the schema), and one not as toISOString writes it no longer matches its signature.
        for (name in listOf("2026-01-01T00:00:00.000Z", "2026-01-01T00:00:00Z")) {
            assertNull(CookieCache.decode(valueOf(f.payload.user.copy(name = name)), f.secret, f.now), name)
        }
        // The signature is of JSON.stringify of what was parsed, not of the bytes as sent: spaces do not matter.
        val decoded = fromBase64Url(f.value)
        val spaced = decoded.replace("\",\"", "\" , \"").replace("{\"", "{ \"")
        assertEquals(f.payload, CookieCache.decode(base64Url(spaced), f.secret, f.now))
    }

    @Test
    fun `a value split into chunks is joined, each part URL-decoded, as getChunkedCookie reads it`() {
        val name = "better-auth.session_data"
        assertEquals("abc", readChunkedCookie(linkedMapOf(name to "abc", "$name.0" to "x"), name))
        assertEquals("a b", readChunkedCookie(linkedMapOf(name to "a%20b"), name))
        assertEquals("a%zz", readChunkedCookie(linkedMapOf(name to "a%zz"), name))
        assertEquals("abcdef", readChunkedCookie(linkedMapOf("$name.1" to "cd", "$name.0" to "ab", "$name.2" to "ef", "$name.01" to "zz", "$name.x" to "y"), name))
        assertEquals("cd", readChunkedCookie(linkedMapOf(name to "", "$name.0" to "cd"), name))
        assertNull(readChunkedCookie(linkedMapOf("other" to "x"), name))
    }
}
