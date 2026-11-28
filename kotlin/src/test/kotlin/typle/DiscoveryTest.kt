package typle

import com.sun.net.httpserver.HttpServer
import typle.auth.SidDiscovery
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// The discovery parts of server/internal/auth/oidc_test.go: Sparklingstadt ID's OpenID Connect discovery document.

/**
 * A server on 127.0.0.1 that answers every request with handle (status, Content-Type or null, body) and counts them;
 * while broken it answers 500.
 */
class FakeServer(private val handle: (path: String, base: String) -> Triple<Int, String?, String>) {
    val broken = AtomicBoolean(false)
    val hits = AtomicInteger(0)
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            val (status, type, body) = if (broken.get()) Triple(500, null, "") else handle(exchange.requestURI.path, base)
            if (type != null) exchange.responseHeaders.set("Content-Type", type)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
    }

    fun stop() = server.stop(0)
}

/** A discovery document at /issuer/.well-known/openid-configuration, as document(base) writes it; 500 elsewhere. */
fun discoveryServer(document: (base: String) -> String) = FakeServer { path, base ->
    if (path == "/issuer/.well-known/openid-configuration") Triple(200, "application/json", document(base)) else Triple(500, null, "")
}

class DiscoveryTest {
    private val servers = ArrayList<FakeServer>()
    private val client = HttpClient.newHttpClient()

    private fun serve(document: (String) -> String) = discoveryServer(document).also { servers += it }

    @AfterTest
    fun stop() = servers.forEach { it.stop() }

    @Test
    fun `TestSIDDiscoveryIsReadOnceItLoads`() {
        val server = serve { base ->
            """{"issuer":"$base/issuer","authorization_endpoint":"$base/authorize","token_endpoint":"$base/token","userinfo_endpoint":"$base/userinfo",""" +
                """"jwks_uri":"../jwks","id_token_signing_alg_values_supported":["RS256",5]}"""
        }
        val base = server.base

        // A provider that cannot be reached is not kept: the next login asks again.
        server.broken.set(true)
        assertFailsWith<Exception> { SidDiscovery.load("$base/issuer/", client) }
        server.broken.set(false)
        val got = SidDiscovery.load("$base/issuer//", client)
        assertEquals("$base/authorize", got.authorizationEndpoint)
        assertEquals("$base/token", got.tokenEndpoint)
        assertEquals("$base/userinfo", got.userInfoEndpoint)
        // jwks_uri is read against the discovery document's URL.
        assertEquals("$base/issuer/jwks", got.jwksUri)
        assertEquals("$base/issuer", got.issuer)
        assertEquals(listOf("RS256"), got.signingAlgs)

        val before = server.hits.get()
        server.broken.set(true)
        assertEquals("$base/issuer", SidDiscovery.load("$base/issuer", client).issuer)
        assertEquals(before, server.hits.get(), "a loaded discovery was fetched again")
    }

    // genericOAuth skips the provider when discovery leaves it without an authorization or token endpoint, or, as typle-r
    // requires verified ID tokens, without an issuer and jwks_uri.
    @Test
    fun `TestSIDDiscoveryMustHaveWhatTheLoginNeeds`() {
        for ((name, document) in mapOf(
            "not json" to "<html>",
            "no authorization" to """{"issuer":"https://id.example","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}""",
            "no token" to """{"issuer":"https://id.example","authorization_endpoint":"https://id.example/a","jwks_uri":"https://id.example/k"}""",
            "no jwks" to """{"issuer":"https://id.example","authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t"}""",
            "no issuer" to """{"authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}""",
            "issuer no url" to """{"issuer":"id.example","authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}""",
            "array" to "[]",
            "endpoint no string" to """{"issuer":"https://id.example","authorization_endpoint":5,"token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}""",
        )) {
            val server = serve { document }
            val failed = runCatching { SidDiscovery.load("${server.base}/issuer", client) }
            assertTrue(failed.isFailure, "$name: loaded ${failed.getOrNull()}")
        }
    }

    // better-fetch reads JSON only of a JSON media type (or of an answer without one); another answer is no document.
    @Test
    fun `a discovery answered as another media type fails`() {
        val document = """{"issuer":"https://id.example","authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}"""
        for ((type, loads) in listOf("text/html" to false, "application/jwk-set+json; charset=utf-8" to true, "APPLICATION/JSON" to true, null to true)) {
            val server = FakeServer { _, _ -> Triple(200, type, document) }.also { servers += it }
            assertEquals(loads, runCatching { SidDiscovery.load(server.base, client) }.isSuccess, "$type")
        }
    }

    // DISCOVERY_RETRY_TIMEOUT_MS: a discovery that does not answer in time fails (10 s; shortened here).
    @Test
    fun `a discovery that does not answer in time fails`() {
        val server = FakeServer { _, _ -> Thread.sleep(3000); Triple(200, "application/json", "{}") }.also { servers += it }
        val started = System.nanoTime()
        assertFailsWith<Exception> { SidDiscovery.load(server.base, client, Duration.ofMillis(300)) }
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2), "the discovery waited past its timeout")
    }
}
