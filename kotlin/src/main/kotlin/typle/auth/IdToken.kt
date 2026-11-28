package typle.auth

import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonParser
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

// The ID token part of server/internal/auth/oidc.go: Sparklingstadt ID's ID tokens are checked as genericOAuth checks them
// (getUserInfo → verifyProviderIdToken → verifyIdToken of @better-auth/core/dist/oauth2/verify-id-token.mjs, which is
// jose's jwtVerify against createRemoteJWKSet of the discovery's jwks_uri). Only ES256 and RS256 are read: the
// algorithms an ID server of Sparklingstadt signs with, written out with the JDK so that what is checked can be read here.

/**
 * A member of a JSON Web Key Set, as jose reads it to pick a key: its fields, "" (or null) when absent. keyOps is
 * key_ops (null when absent); badField a field of the wrong type, which makes jose skip the key.
 */
data class Jwk(
    val kty: String = "", val kid: String = "", val alg: String = "", val use: String = "", val crv: String = "",
    val x: String = "", val y: String = "", val n: String = "", val e: String = "",
    val keyOps: List<String>? = null,
    val badField: Boolean = false,
    val hasKid: Boolean = false, val hasAlg: Boolean = false, val hasUse: Boolean = false,
)

/** A JSON Web Key Set. */
data class Jwks(val keys: List<Jwk>)

/** An ID token that does not check out. */
open class IdTokenRefused(message: String) : Exception(message)

/** jose's JWKSNoMatchingKey: no key of the set can check the token, for which a remote set is fetched again. */
class NoMatchingKey : IdTokenRefused("auth: no key of the JSON Web Key Set matches the ID token")

object IdTokens {
    /** ID_TOKEN_CLOCK_TOLERANCE_SECONDS: exp, nbf and iat may be 30 s off. */
    private const val TOLERANCE = 30

    /** ID_TOKEN_REQUIRED_CLAIMS. */
    private val requiredClaims = listOf("iss", "sub", "aud", "exp", "iat")

    /** The algorithms read here, with the key type and curve each needs (jose's JWS table). */
    private val algs = mapOf("ES256" to ("EC" to "P-256"), "RS256" to ("RSA" to ""))

    /** P-256's parameters, as the JDK has them. */
    private val p256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
        .apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)

    /** ParseJWKS: a key set read as jose reads it (isJwkSet), an object whose keys is an array of objects. */
    fun parseJwks(text: String): Jwks {
        val set = try { JsonParser.parse(text) } catch (_: Exception) { null } as? JsObject
            ?: throw IOException("auth: the JSON Web Key Set is not an object")
        val list = set["keys"] as? JsArray ?: throw IOException("auth: the JSON Web Key Set has no keys")
        return Jwks(list.map { item ->
            val fields = item as? JsObject ?: throw IOException("auth: a member of the JSON Web Key Set is not an object")
            var bad = false
            fun text(name: String): String {
                if (!fields.containsKey(name)) return ""
                return fields[name] as? String ?: "".also { bad = true }
            }
            if (fields.containsKey("ext") && fields["ext"] !is Boolean) bad = true
            var keyOps: List<String>? = null
            if (fields.containsKey("key_ops")) {
                val ops = fields["key_ops"] as? JsArray
                if (ops == null) bad = true
                val seen = HashSet<String>()
                keyOps = (ops ?: JsArray()).map { op ->
                    val s = op as? String
                    if (s == null || !seen.add(s)) bad = true
                    s ?: ""
                }
            }
            Jwk(
                kty = text("kty"), kid = text("kid"), alg = text("alg"), use = text("use"), crv = text("crv"),
                x = text("x"), y = text("y"), n = text("n"), e = text("e"), keyOps = keyOps, badField = bad,
                hasKid = fields.containsKey("kid"), hasAlg = fields.containsKey("alg"), hasUse = fields.containsKey("use"),
            )
        })
    }

    /** base64url without padding, as Go's RawURLEncoding reads it; null when it is not. */
    private fun b64(s: String): ByteArray? {
        if (s.contains('=')) return null
        return try { Base64.getUrlDecoder().decode(s) } catch (_: IllegalArgumentException) { null }
    }

    /**
     * verifyIdToken: the token's claims when it is a JWS of ES256 or RS256 (and of algorithms, when not empty: the
     * discovery's id_token_signing_alg_values_supported) signed by the one key of keys it can name, issued by issuer for
     * audience, with iss, sub, aud, exp and iat, exp not passed and nbf reached (30 s of tolerance either way), and, when
     * nonce is not empty, that nonce. Claims are JSON as JSON.parse reads it. A token that does not check out is
     * IdTokenRefused (NoMatchingKey when no key of the set can check it).
     */
    fun verify(token: String, keys: Jwks, issuer: String, audience: String, nonce: String, now: Instant, algorithms: List<String> = emptyList()): JsObject {
        if (audience.isEmpty()) throw IdTokenRefused("auth: ID token audience is not configured")
        val parts = token.split('.')
        if (parts.size != 3) throw IdTokenRefused("auth: the ID token is not a compact JWS")
        val headerJson = b64(parts[0]) ?: throw IdTokenRefused("auth: the ID token's header is not base64url")
        val header = parseObject(headerJson) ?: throw IdTokenRefused("auth: the ID token's header is not a JSON object")
        if (header.containsKey("crit")) throw IdTokenRefused("auth: the ID token has critical header parameters")
        val alg = header["alg"] as? String ?: ""
        val (kty, crv) = algs[alg] ?: throw IdTokenRefused("auth: the ID token's alg \"$alg\" is not allowed")
        if (algorithms.isNotEmpty() && alg !in algorithms) throw IdTokenRefused("auth: the ID token's alg \"$alg\" is not allowed")
        val hasKid = header.containsKey("kid")
        val kid = header["kid"] as? String

        // The key: createLocalJWKSet's isUsableJWK, which must leave exactly one.
        val candidates = keys.keys.filter { key ->
            !key.badField && (key.keyOps == null || "verify" in key.keyOps) && key.kty == kty &&
                (!hasKid || kid != null && key.hasKid && key.kid == kid) && (!key.hasAlg || key.alg == alg) &&
                (!key.hasUse || key.use == "sig") && (crv.isEmpty() || key.crv == crv)
        }
        when (candidates.size) {
            0 -> throw NoMatchingKey()
            1 -> {}
            else -> throw IdTokenRefused("auth: several keys of the JSON Web Key Set match the ID token")
        }
        val signature = b64(parts[2]) ?: throw IdTokenRefused("auth: the ID token's signature is not base64url")
        verifySignature(candidates[0], alg, (parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII), signature)

        val payloadJson = b64(parts[1]) ?: throw IdTokenRefused("auth: the ID token's payload is not base64url")
        val claims = parseObject(payloadJson) ?: throw IdTokenRefused("auth: the ID token's payload is not a JSON object")
        for (name in requiredClaims) if (!claims.containsKey(name)) throw IdTokenRefused("auth: the ID token has no $name")
        if (claims["iss"] != issuer) throw IdTokenRefused("auth: the ID token's iss is not the issuer")
        when (val aud = claims["aud"]) {
            is String -> if (aud != audience) throw IdTokenRefused("auth: the ID token is not for this client")
            is JsArray -> if (audience !in aud) throw IdTokenRefused("auth: the ID token is not for this client")
            else -> throw IdTokenRefused("auth: the ID token's aud is not a string or a list")
        }
        val seconds = now.epochSecond.toDouble()
        if (claims["iat"] !is Double) throw IdTokenRefused("auth: the ID token's iat is not a number")
        if (claims.containsKey("nbf")) {
            val at = claims["nbf"] as? Double
            if (at == null || at > seconds + TOLERANCE) throw IdTokenRefused("auth: the ID token is not yet valid")
        }
        val exp = claims["exp"] as? Double
        if (exp == null || exp <= seconds - TOLERANCE) throw IdTokenRefused("auth: the ID token has expired")
        if (nonce.isNotEmpty() && claims["nonce"] != nonce) throw IdTokenRefused("auth: the ID token's nonce does not match")
        return claims
    }

    private fun parseObject(bytes: ByteArray): JsObject? = try {
        JsonParser.parse(String(bytes, Charsets.UTF_8)) as? JsObject
    } catch (_: Exception) {
        null
    }

    /**
     * Checks an ES256 (r and s of 32 bytes each, on P-256) or RS256 (PKCS #1 v1.5, a key of 2048 bits or more) signature
     * of input; IdTokenRefused when it does not check out.
     */
    private fun verifySignature(key: Jwk, alg: String, input: ByteArray, signature: ByteArray) {
        val (public: PublicKey, algorithm) = when (alg) {
            "ES256" -> {
                val x = b64(key.x)
                val y = b64(key.y)
                if (x == null || y == null || x.size != 32 || y.size != 32) throw IdTokenRefused("auth: the EC key is not of P-256")
                val point = ECPoint(BigInteger(1, x), BigInteger(1, y))
                if (!onP256(point)) throw IdTokenRefused("auth: the EC key is not a point of P-256")
                if (signature.size != 64) throw IdTokenRefused("auth: the ID token's signature does not check out")
                KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, p256)) to "SHA256withECDSAinP1363Format"
            }
            "RS256" -> {
                val n = b64(key.n)
                val e = b64(key.e)
                if (n == null || e == null || n.isEmpty() || e.isEmpty() || e.size > 4) throw IdTokenRefused("auth: the RSA key is malformed")
                val modulus = BigInteger(1, n)
                if (modulus.bitLength() < 2048) throw IdTokenRefused("auth: RS256 requires a key of 2048 bits or more")
                KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, BigInteger(1, e))) to "SHA256withRSA"
            }
            else -> throw IdTokenRefused("auth: alg \"$alg\" is not read")
        }
        val checks = try {
            Signature.getInstance(algorithm).run {
                initVerify(public)
                update(input)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
        if (!checks) throw IdTokenRefused("auth: the ID token's signature does not check out")
    }

    /** Whether a point (with coordinates below p) is on P-256: y² = x³ + ax + b (mod p). */
    private fun onP256(point: ECPoint): Boolean {
        val p = (p256.curve.field as java.security.spec.ECFieldFp).p
        val x = point.affineX
        val y = point.affineY
        if (x >= p || y >= p) return false
        val right = x.pow(3).add(p256.curve.a.multiply(x)).add(p256.curve.b).mod(p)
        return y.pow(2).mod(p) == right
    }
}

/**
 * The remote key sets, as createRemoteJWKSet keeps one per provider for the instance's life: fetched when first needed
 * and again once 10 minutes old, and, for a token that names a key the set lacks, once more if the last fetch is 30 s old.
 * Their ages are of the process's clock (the request's clock is the tests' to move).
 */
object RemoteKeys {
    private val MAX_AGE: Duration = Duration.ofMinutes(10)
    private val COOLDOWN: Duration = Duration.ofSeconds(30)

    /** How long a fetch of the key set may take: 5 s (jose's timeoutDuration). */
    val TIMEOUT: Duration = Duration.ofSeconds(5)

    private class KeySet(val keys: Jwks, val fetchedAt: Instant)

    private val sets = ConcurrentHashMap<String, KeySet>()

    /** For the tests: makes the set of at as old as age. */
    internal fun age(at: String, age: Duration) {
        sets.computeIfPresent(at) { _, set -> KeySet(set.keys, Instant.now().minus(age)) }
    }

    /**
     * jose's fetchJwks: a GET of the key set (Accept: application/json, application/jwk-set+json) that must be answered
     * 200, without following a redirect, within 5 s, with a key set (IOException otherwise).
     */
    fun fetch(client: HttpClient, at: String, timeout: Duration = TIMEOUT): Jwks {
        val request = try {
            HttpRequest.newBuilder(URI(at)).timeout(timeout).GET()
                .header("Accept", "application/json, application/jwk-set+json").header("User-Agent", "jose/v6.2.18").build()
        } catch (error: Exception) {
            throw ProviderUnreachable("auth: $at is no URL", error)
        }
        val (status, _, text) = ProviderFetch.send(client, request, timeout, refuseRedirects = false)
        if (status != 200) throw IOException("auth: expected 200 OK from the JSON Web Key Set HTTP response")
        return IdTokens.parseJwks(text)
    }

    private fun load(client: HttpClient, at: String): KeySet = KeySet(fetch(client, at), Instant.now()).also { sets[at] = it }

    /**
     * VerifyRemoteIDToken: IdTokens.verify with the key set of jwksUri, kept as createRemoteJWKSet keeps it. A key set that
     * cannot be fetched fails the token (an exception), as verifyProviderIdToken turns every error into false.
     */
    fun verify(client: HttpClient, jwksUri: String, token: String, issuer: String, audience: String, nonce: String, now: Instant,
               algorithms: List<String>): JsObject {
        var set = sets[jwksUri]
        if (set == null || !set.fetchedAt.plus(MAX_AGE).isAfter(Instant.now())) set = load(client, jwksUri)
        return try {
            IdTokens.verify(token, set.keys, issuer, audience, nonce, now, algorithms)
        } catch (missing: NoMatchingKey) {
            if (set.fetchedAt.plus(COOLDOWN).isAfter(Instant.now())) throw missing
            IdTokens.verify(token, load(client, jwksUri).keys, issuer, audience, nonce, now, algorithms)
        }
    }
}
