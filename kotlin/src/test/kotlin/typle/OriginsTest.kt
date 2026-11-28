package typle

import typle.auth.decodeFormComponent
import typle.auth.queryValues
import typle.auth.safeRelativeUrl
import typle.auth.trustedUrl
import typle.auth.urlOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The pure logic under originCheckMiddleware: new URL(url).origin, isSafeRelativeURL, and URLSearchParams' decoding. */
class OriginsTest {
    @Test
    fun `urlOrigin is the origin new URL gives an http(s) URL`() {
        for ((raw, origin) in mapOf(
            "http://localhost:3000" to "http://localhost:3000",
            "HTTP://LOCALHOST:3000/x?y#z" to "http://localhost:3000",
            "http://localhost:80/" to "http://localhost",
            "https://typle.example:443" to "https://typle.example",
            "https://typle.example:0443" to "https://typle.example",
            "https://typle.example:8443" to "https://typle.example:8443",
            "http://localhost:/" to "http://localhost",
            " \u0001http://localhost:3000 " to "http://localhost:3000",
            "ht\ttp://loc\nalhost:3000" to "http://localhost:3000",
            "http:localhost:3000" to "http://localhost:3000",
            "http:\\\\localhost:3000" to "http://localhost:3000",
            "http:///localhost:3000" to "http://localhost:3000",
            "http://user:pass@localhost:3000" to "http://localhost:3000",
            "http://@localhost" to "http://localhost",
            "http://localhost:3000@evil.example" to "http://evil.example",
            "http://evil.example\\@localhost:3000" to "http://evil.example",
            "http://evil.example#@localhost:3000" to "http://evil.example",
            "http://evil.example?@localhost:3000" to "http://evil.example",
            "http://local%68ost:3000" to "http://localhost:3000",
            "http://127.1:3101" to "http://127.0.0.1:3101",
            "http://0x7f.0.0.1:3101" to "http://127.0.0.1:3101",
            "http://2130706433/" to "http://127.0.0.1",
            "http://[::1]:3000" to "http://[::1]:3000",
        )) {
            assertEquals(origin, urlOrigin(raw), raw)
        }
        for (raw in listOf("", "/signin", "//localhost:3000", "localhost:3000", "javascript:alert(1)", "ftp://localhost", "http://",
            "http://localhost@", "http://local host", "http://localhost:3000:3000", "http://localhost:65536", "http://localhost:x",
            "http://a<b", "http://a%25b", "http://1.2.3.256", "http://1.2.3.4.5", "http://[::1", "http://[::1]x", "1http://a", "null",
            // Not ASCII: refused, as the JDK's IDNA2003 reads these otherwise than Node (UTS 46) does.
            "http://bücher.example", "http://local\u200Dhost:3000", "http://local\u200Chost:3000", "http://local\u1806host:3000",
            "http://stra\u00DFe.example", "http://\u03C2.example", "http://local%E1%A0%86host:3000")) {
            assertEquals(null, urlOrigin(raw), raw)
        }
    }

    @Test
    fun `isSafeRelativeURL, and the one trusted origin`() {
        for (path in listOf("/", "/play", "/play?x=//evil.example#y", "/a%2", "/%41", "/play?next=%2F%2Fevil")) assertTrue(safeRelativeUrl(path), path)
        for (path in listOf("", "play", "//evil", "/\\evil", "/a\tb", "/a\u0085", "/%2F/evil", "/a%5cb", "/a%5C")) assertFalse(safeRelativeUrl(path), path)
        assertTrue(trustedUrl("/play", "http://localhost:3000", allowRelativePaths = true))
        assertFalse(trustedUrl("/play", "http://localhost:3000", allowRelativePaths = false))
        assertTrue(trustedUrl("http://localhost:3000/x", "http://localhost:3000", allowRelativePaths = false))
        assertFalse(trustedUrl("http://localhost:3001/x", "http://localhost:3000", allowRelativePaths = true))
    }

    @Test
    fun `URLSearchParams decodes a query`() {
        assertEquals("a b+c", decodeFormComponent("a+b%2Bc"))
        assertEquals("%zz%4", decodeFormComponent("%zz%4"))
        assertEquals("é", decodeFormComponent("%C3%A9"))
        assertEquals("�", decodeFormComponent("%C3"))
        assertEquals(listOf("/a", "/b", ""), queryValues("callbackURL=/a&x=1&&callback%55RL=/b&callbackURL", "callbackURL"))
        assertEquals(emptyList(), queryValues("", "callbackURL"))
    }
}
