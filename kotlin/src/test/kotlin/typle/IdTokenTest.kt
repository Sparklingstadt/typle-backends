package typle

import com.sun.net.httpserver.HttpServer
import typle.auth.IdTokens
import typle.auth.Jwks
import typle.auth.ProviderFetch
import typle.auth.RemoteKeys
import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonWriter
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// The ID token parts of server/internal/auth/oidc_test.go (TestVerifyIDToken, TestRemoteKeysAreFetchedAgainForANewKey) and
// the keys and signatures of jwt_helpers_test.go: JSON Web Tokens signed with a P-256 key (ES256) or an RSA key (RS256),
// as an ID server signs them.

object Jwt {
    fun ecKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun rsaKey(bits: Int = 2048): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()

    fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** The unsigned big-endian bytes of n, left-padded to size (or as they are when size is 0). */
    private fun bytes(n: BigInteger, size: Int = 0): ByteArray {
        val raw = n.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        return if (size == 0 || raw.size == size) raw else ByteArray(size - raw.size) + raw
    }

    /** The public JWK of key, with kid when not empty. */
    fun jwkOf(key: KeyPair, kid: String = ""): JsObject {
        val jwk = JsObject()
        when (val public = key.public) {
            is ECPublicKey -> {
                jwk["kty"] = "EC"
                jwk["crv"] = "P-256"
                jwk["x"] = b64(bytes(public.w.affineX, 32))
                jwk["y"] = b64(bytes(public.w.affineY, 32))
            }
            is RSAPublicKey -> {
                jwk["kty"] = "RSA"
                jwk["n"] = b64(bytes(public.modulus))
                jwk["e"] = b64(bytes(public.publicExponent))
            }
        }
        if (kid.isNotEmpty()) jwk["kid"] = kid
        return jwk
    }

    fun setOf(vararg jwks: JsObject): String = JsonWriter.stringify(JsObject().apply { put("keys", JsArray().apply { addAll(jwks) }) })

    fun jwksOf(vararg jwks: JsObject): Jwks = IdTokens.parseJwks(setOf(*jwks))

    /** claims signed with key under header (alg and kid set in it by the caller). */
    fun sign(key: KeyPair, header: Map<String, Any?>, claims: Map<String, Any?>): String {
        val input = b64(JsonWriter.stringify(header).toByteArray()) + "." + b64(JsonWriter.stringify(claims).toByteArray())
        val algorithm = if (key.public is ECPublicKey) "SHA256withECDSAinP1363Format" else "SHA256withRSA"
        val signature = Signature.getInstance(algorithm).run {
            initSign(key.private)
            update(input.toByteArray())
            sign()
        }
        return input + "." + b64(signature)
    }
}

class IdTokenTest {
    private val now: Instant = Instant.parse("2026-11-28T12:00:00Z")
    private val ec = Jwt.ecKey()
    private val rsa = Jwt.rsaKey()
    private val other = Jwt.ecKey()
    private val keys = Jwt.jwksOf(Jwt.jwkOf(ec, "e"), Jwt.jwkOf(rsa, "r"))

    private fun claims(change: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        val c = linkedMapOf<String, Any?>("iss" to "https://id.example", "sub" to "abc", "aud" to "client", "iat" to now.epochSecond,
            "exp" to now.epochSecond + 300, "nonce" to "n", "email_verified" to true)
        for ((k, v) in change) if (v == null) c.remove(k) else c[k] = v
        return c
    }

    private fun verify(token: String, keys: Jwks, algs: List<String> = emptyList()) =
        IdTokens.verify(token, keys, "https://id.example", "client", "n", now, algs)

    // An ES256 token whose signature is DER (SHA256withECDSA), not the raw r||s of JWS (P1363).
    private fun derSigned(header: Map<String, Any?>): String {
        val input = Jwt.b64(JsonWriter.stringify(header).toByteArray()) + "." + Jwt.b64(JsonWriter.stringify(claims()).toByteArray())
        val signature = Signature.getInstance("SHA256withECDSA").run { initSign(ec.private); update(input.toByteArray()); sign() }
        return input + "." + Jwt.b64(signature)
    }

    private fun es(header: Map<String, Any?>, claims: Map<String, Any?>) = Jwt.sign(ec, header, claims)

    @Test
    fun `TestVerifyIDToken`() {
        val got = IdTokens.verify(es(mapOf("alg" to "ES256", "kid" to "e"), claims()), keys, "https://id.example", "client", "n", now, listOf("ES256"))
        assertEquals("abc", got["sub"])
        assertEquals(true, got["email_verified"])
        verify(Jwt.sign(rsa, mapOf("alg" to "RS256", "kid" to "r"), claims()), keys)
        // A token without a kid is checked with the one key of its type; a key without a kid serves only such a token.
        verify(Jwt.sign(rsa, mapOf("alg" to "RS256"), claims()), keys)
        verify(es(mapOf("alg" to "ES256"), claims()), Jwt.jwksOf(Jwt.jwkOf(ec)))
        // An audience among several, and an exp within the tolerance, pass.
        verify(es(mapOf("alg" to "ES256", "kid" to "e"), claims(mapOf("aud" to listOf("x", "client"), "exp" to now.epochSecond - 20))), keys)
        // No nonce expected: none is checked.
        IdTokens.verify(es(mapOf("alg" to "ES256", "kid" to "e"), claims(mapOf("nonce" to null))), keys, "https://id.example", "client", "", now)

        val kid = mapOf("alg" to "ES256", "kid" to "e")
        val ecJwk = Jwt.jwkOf(ec)
        fun ecWith(vararg extra: Pair<String, Any?>) = JsObject().apply {
            put("kty", "EC"); put("crv", "P-256"); put("kid", "e"); put("x", ecJwk["x"]); put("y", ecJwk["y"]); extra.forEach { put(it.first, it.second) }
        }
        val signed = es(kid, claims())
        for ((name, case) in mapOf(
            "another key" to Triple(Jwt.sign(other, kid, claims()), keys, emptyList()),
            "kid of no key" to Triple(es(mapOf("alg" to "ES256", "kid" to "z"), claims()), keys, emptyList()),
            "kid, key without kid" to Triple(signed, Jwt.jwksOf(Jwt.jwkOf(ec)), emptyList()),
            "two keys, no kid" to Triple(es(mapOf("alg" to "ES256"), claims()), Jwt.jwksOf(Jwt.jwkOf(ec), Jwt.jwkOf(other, "o")), emptyList()),
            "key of another alg" to Triple(signed, Jwt.jwksOf(ecWith("alg" to "ES384")), emptyList()),
            "key for encryption" to Triple(signed, Jwt.jwksOf(ecWith("use" to "enc")), emptyList()),
            "alg not offered" to Triple(signed, keys, listOf("RS256")),
            "alg none" to Triple(es(mapOf("alg" to "none", "kid" to "e"), claims()), keys, emptyList()),
            "alg HS256" to Triple(es(mapOf("alg" to "HS256", "kid" to "e"), claims()), keys, emptyList()),
            "crit" to Triple(es(mapOf("alg" to "ES256", "kid" to "e", "crit" to listOf("exp")), claims()), keys, emptyList()),
            "another iss" to Triple(es(kid, claims(mapOf("iss" to "https://evil.example"))), keys, emptyList()),
            "another aud" to Triple(es(kid, claims(mapOf("aud" to "other"))), keys, emptyList()),
            "exp past" to Triple(es(kid, claims(mapOf("exp" to now.epochSecond - 30))), keys, emptyList()),
            "exp not a number" to Triple(es(kid, claims(mapOf("exp" to "soon"))), keys, emptyList()),
            "nbf ahead" to Triple(es(kid, claims(mapOf("nbf" to now.epochSecond + 31))), keys, emptyList()),
            "another nonce" to Triple(es(kid, claims(mapOf("nonce" to "m"))), keys, emptyList()),
            "no nonce" to Triple(es(kid, claims(mapOf("nonce" to null))), keys, emptyList()),
            "no sub" to Triple(es(kid, claims(mapOf("sub" to null))), keys, emptyList()),
            "no iat" to Triple(es(kid, claims(mapOf("iat" to null))), keys, emptyList()),
            "no exp" to Triple(es(kid, claims(mapOf("exp" to null))), keys, emptyList()),
            "iat not a number" to Triple(es(kid, claims(mapOf("iat" to "now"))), keys, emptyList()),
            "DER-encoded ES256 signature" to Triple(derSigned(kid), keys, emptyList()),
            "not a JWT" to Triple("a.b", keys, emptyList()),
            "payload no JSON object" to Triple(signed.substringBefore('.') + "." + Jwt.b64("[1]".toByteArray()) + ".x", keys, emptyList()),
            // Beyond Go's cases: key_ops without verify, a key field of the wrong type, an RSA key under 2048 bits.
            "key_ops without verify" to Triple(signed, Jwt.jwksOf(ecWith("key_ops" to listOf("sign"))), emptyList()),
            "ext not a boolean" to Triple(signed, Jwt.jwksOf(ecWith("ext" to "yes")), emptyList()),
            "RSA of 1024 bits" to Jwt.rsaKey(1024).let { small -> Triple(Jwt.sign(small, mapOf("alg" to "RS256", "kid" to "s"), claims()), Jwt.jwksOf(Jwt.jwkOf(small, "s")), emptyList()) },
        )) {
            val (token, set, algs) = case
            assertFailsWith<Exception>(name) { verify(token, set, algs) }
        }
        // key_ops with verify is usable.
        verify(signed, Jwt.jwksOf(ecWith("key_ops" to listOf("verify"), "use" to "sig", "alg" to "ES256")))
        // A signature that is not of the token: another payload.
        val parts = signed.split('.').toMutableList()
        parts[1] = Jwt.b64("""{"iss":"https://id.example","sub":"xyz","aud":"client","iat":1,"exp":9999999999,"nonce":"n"}""".toByteArray())
        assertFailsWith<Exception> { verify(parts.joinToString("."), keys) }
    }

    // The key set is fetched from the ID server and kept 10 minutes; a token naming a key it lacks fetches it again, at
    // most once in 30 s (jose's createRemoteJWKSet).
    @Test
    fun `TestRemoteKeysAreFetchedAgainForANewKey`() {
        val first = Jwt.ecKey()
        val second = Jwt.ecKey()
        val served = AtomicReference(Jwt.setOf(Jwt.jwkOf(first, "1")))
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            val body = served.get().toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val at = "http://127.0.0.1:${server.address.port}/jwks"
            val claims = mapOf("iss" to "https://id.example", "sub" to "abc", "aud" to "client", "iat" to now.epochSecond, "exp" to now.epochSecond + 300)
            fun verify(key: KeyPair, kid: String) = RemoteKeys.verify(ProviderFetch.defaultClient, at,
                Jwt.sign(key, mapOf("alg" to "ES256", "kid" to kid), claims), "https://id.example", "client", "", now, emptyList())
            verify(first, "1")
            assertEquals(1, hits.get())
            verify(first, "1")
            assertEquals(1, hits.get())
            // A new key within 30 s of the fetch is not fetched.
            served.set(Jwt.setOf(Jwt.jwkOf(first, "1"), Jwt.jwkOf(second, "2")))
            assertFailsWith<Exception> { verify(second, "2") }
            assertEquals(1, hits.get())
            RemoteKeys.age(at, Duration.ofSeconds(31))
            verify(second, "2")
            assertEquals(2, hits.get())
            // Once 10 minutes old the set is fetched again before it is used.
            RemoteKeys.age(at, Duration.ofMinutes(10))
            verify(first, "1")
            assertEquals(3, hits.get())
        } finally {
            server.stop(0)
        }
    }

    // jose's fetchJwks: an answer other than 200 (a redirect too, which is not followed), or no key set, fails the token.
    @Test
    fun `a key set that cannot be fetched fails the token`() {
        for ((status, body) in listOf(302 to "", 500 to "", 200 to "[]", 200 to """{"keys":[1]}""")) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                if (status == 302) exchange.responseHeaders.set("Location", "/elsewhere")
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            server.start()
            try {
                val at = "http://127.0.0.1:${server.address.port}/jwks"
                val failed = runCatching { RemoteKeys.fetch(ProviderFetch.defaultClient, at) }
                assertTrue(failed.isFailure, "$status $body: ${failed.getOrNull()}")
            } finally {
                server.stop(0)
            }
        }
    }
}
