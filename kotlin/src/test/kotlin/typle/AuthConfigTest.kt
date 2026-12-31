package typle

import typle.auth.cookieCacheSeconds
import typle.auth.pathAllowed
import typle.server.Backend
import typle.server.LoginSettings
import typle.server.Request
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** server/internal/auth/paths_test.go and server/internal/web/config_test.go. */
class AuthConfigTest {
    private data class PathCase(val method: String, val path: String, val local: Boolean, val demo: Boolean, val want: Boolean)

    @Test
    fun `PathAllowed`() {
        val cases = listOf(
            PathCase("GET", "/api/auth/get-session", false, false, true),
            PathCase("POST", "/api/auth/get-session", false, false, false),
            PathCase("POST", "/api/auth/sign-out", false, false, true),
            PathCase("POST", "/api/auth/sign-in/social", false, false, true),
            PathCase("GET", "/api/auth/callback/github", false, false, true),
            PathCase("GET", "/api/auth/callback/sid", false, false, false),
            PathCase("GET", "/api/auth/callback/ffpf", false, false, false),
            PathCase("POST", "/api/auth/sign-in/local", false, false, false),
            PathCase("POST", "/api/auth/sign-in/local", true, false, true),
            PathCase("POST", "/api/auth/sign-in/demo", false, true, true),
            PathCase("POST", "/api/auth/sign-in/email", true, true, false),
            PathCase("GET", "/api/auth/session", false, false, false),
            PathCase("GET", "/api/auth", false, false, false),
        )
        for (c in cases) {
            assertEquals(c.want, pathAllowed(c.method, c.path, c.local, c.demo, false), "pathAllowed(${c.method} ${c.path}, ${c.local}, ${c.demo})")
        }
        for (path in listOf("sign-up/email", "sign-in/email", "send-verification-email", "confirm-email", "request-password-reset", "reset-password", "change-password")) {
            assertEquals(true, pathAllowed("POST", "/api/auth/$path", false, false, true), path)
            assertEquals(false, pathAllowed("POST", "/api/auth/$path", true, true, false), path)
            assertEquals(false, pathAllowed("GET", "/api/auth/$path", true, true, true), path)
        }
    }

    @Test
    fun `CookieCacheSeconds`() {
        val cases = mapOf("" to 300, "3" to 3, "300" to 300, "301" to 300, "0" to 300, "1.5" to 300, "-1" to 300, " 3" to 300,
            "007" to 7, "99999999999999999999" to 300)
        for ((input, want) in cases) assertEquals(want, cookieCacheSeconds(input), "cookieCacheSeconds(\"$input\")")
    }

    private class LocalCase(val name: String, val env: Map<String, String>, val base: String, val want: Boolean)

    @Test
    fun `LocalLoginAllowed`() {
        val on = mapOf("LOCAL_DEVELOPMENT_LOGIN" to "1")
        val cases = listOf(
            LocalCase("127", on, "http://127.0.0.1:3101", true),
            LocalCase("localhost", on, "http://localhost", true),
            LocalCase("ipv6", on, "http://[::1]:3000", true),
            LocalCase("https", on, "https://127.0.0.1", false),
            LocalCase("vercel", on + ("VERCEL" to "1"), "http://127.0.0.1", false),
            LocalCase("lan without host", on, "http://192.168.1.5", false),
            LocalCase("lan with host", on + ("LOCAL_DEVELOPMENT_LAN_HOST" to "192.168.1.5"), "http://192.168.1.5", true),
            LocalCase("public", on + ("LOCAL_DEVELOPMENT_LAN_HOST" to "8.8.8.8"), "http://8.8.8.8", false),
            LocalCase("off", emptyMap(), "http://127.0.0.1", false),
        )
        for (c in cases) assertEquals(c.want, LoginSettings.localLoginAllowed(c.env, c.base), c.name)
        assertEquals(false, LoginSettings.localLoginAllowed(on, null), "no base")
    }

    @Test
    fun `LoginFromEnv providers`() {
        val env = mutableMapOf("AUTH_URL" to "http://localhost:3000", "AUTH_GITHUB_ID" to "id", "AUTH_GITHUB_SECRET" to "s",
            "CRON_SECRET" to "c", "COOKIE_CACHE_SECONDS" to "3")
        var l = assertNotNull(LoginSettings.read(env))
        assertEquals("id", l.github?.id)
        assertEquals("c", l.cronSecret)
        assertEquals(3, l.cookieCacheSeconds)
        env.remove("AUTH_GITHUB_SECRET")
        l = assertNotNull(LoginSettings.read(env))
        assertNull(l.github)
    }

    @Test
    fun `LoginFromEnv reads NODE_ENV and the local login`() {
        for (value in listOf("", "production", "development")) {
            assertEquals(value, LoginSettings.read(mapOf("AUTH_URL" to "http://localhost:3000", "NODE_ENV" to value))!!.nodeEnv)
        }
        val local = LoginSettings.read(mapOf("AUTH_URL" to "http://localhost:3000", "LOCAL_DEVELOPMENT_LOGIN" to "1"))!!
        assertTrue(local.localLogin)
        assertEquals(false, LoginSettings.read(mapOf("AUTH_URL" to "http://localhost:3000"))!!.localLogin)
        assertEquals(300, LoginSettings.read(mapOf("AUTH_URL" to "http://localhost:3000"))!!.cookieCacheSeconds)
    }

    private fun request(method: String, path: String) = Request(method, path, emptyList()) { ByteArray(0) }

    private val securityHeaders = listOf(
        "X-Frame-Options" to "DENY",
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "strict-origin-when-cross-origin",
        "Permissions-Policy" to "camera=(), microphone=(), geolocation=()",
        "Content-Security-Policy" to "frame-ancestors 'none'; base-uri 'self'; object-src 'none'",
    )

    @Test
    fun `an unknown auth path is 404 notFound, and the account and demo routes answer 405 with Allow`() {
        val backend = Backend(true, { null }, { LoginSettings.read(mapOf("AUTH_URL" to "http://localhost:3000")) })
        for ((method, path) in listOf("GET" to "/api/auth/list-sessions", "POST" to "/api/auth/sign-in/local", "POST" to "/api/auth/callback/github")) {
            val response = backend.handle(request(method, path))
            assertEquals(404, response.status, "$method $path")
            assertEquals("{\"error\":\"notFound\"}\n", response.text(), "$method $path")
            for ((name, value) in securityHeaders) {
                assertEquals(listOf(value), response.headers.filter { it.first == name }.map { it.second }, "$path $name")
            }
            assertEquals("kotlin", response.header("x-typle-backend"))
        }
        for ((path, allow) in mapOf("/api/account/signout-everywhere" to "POST", "/api/demo/reset" to "GET")) {
            val response = backend.handle(request("PATCH", path))
            assertEquals(405, response.status, path)
            assertEquals(allow, response.header("Allow"), path)
        }
    }

    @Test
    fun `every allowed auth path is served, and nothing is outside the comparison`() {
        // The callback is served: without BETTER_AUTH_SECRET Better Auth does not start (500 without a body), not 404.
        val backend = Backend(true, { null }, { LoginSettings.read(mapOf("AUTH_URL" to "http://localhost:3000")) })
        val response = backend.handle(request("GET", "/api/auth/callback/github"))
        assertEquals(500 to "", response.status to response.text())
        assertEquals(404, Backend(false, { null }, { null }).handle(request("GET", "/api/auth/get-session")).status)
    }
}
