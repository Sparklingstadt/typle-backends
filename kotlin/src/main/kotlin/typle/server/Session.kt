package typle.server

import typle.auth.GitHubEndpoints
import typle.auth.OAuthClient
import typle.auth.SIDConfig
import typle.auth.cookieCacheSeconds
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// src/server/settings.ts, src/server/authUser.ts and src/server/betterAuth.ts: the login settings, and the login cookie
// Better Auth sets, the session token signed with BETTER_AUTH_SECRET as better-call's signCookieValue signs it. The
// cookie only names a session; who is signed in, and until when, is the session's row in typle_auth_sessions
// (Account.databaseSessions). Only reading is served here: typle-r signs the users in, and sign is kept for the tests.

/**
 * The login settings (Login of server/internal/web/config.go): the app's origin (AUTH_URL) and whether it is https,
 * BETTER_AUTH_SECRET (empty when it is not set), whether the shared demo account's login is on (DEMO_LOGIN is exactly 1),
 * and the rest of what the /api/auth logins read from the environment.
 */
class LoginSettings(
    val origin: String,
    val secret: String,
    val demoLogin: Boolean,
    val secure: Boolean,
    /** Whether the made-up login for development on this machine is on (localLoginAllowed). */
    val localLogin: Boolean = false,
    /** The GitHub login's client: null unless AUTH_GITHUB_ID and AUTH_GITHUB_SECRET are both set. */
    val github: OAuthClient? = null,
    /** The Sparklingstadt ID login: null unless AUTH_SID_ISSUER, AUTH_SID_ID and AUTH_SID_SECRET are all set. */
    val sid: SIDConfig? = null,
    /** CRON_SECRET, with which Vercel Cron calls /api/demo/reset. */
    val cronSecret: String = "",
    /** COOKIE_CACHE_SECONDS read by cookieCacheSeconds. */
    val cookieCacheSeconds: Int = 300,
    /** NODE_ENV: Better Auth limits the rate of /api/auth requests only when it is "production". */
    val nodeEnv: String = "",
    /** The URLs of the GitHub login, replaced by the tests. */
    val githubEndpoints: GitHubEndpoints = GitHubEndpoints.DEFAULT,
) {
    companion object {
        /**
         * readLoginSettings: null when AUTH_URL is not an http(s) URL with a host, which the routes answer with 503
         * authUnavailable. BETTER_AUTH_SECRET is read trimmed, as betterAuthSettings of src/server/authUser.ts reads it;
         * without it the routes that need the login answer 503 databaseUnavailable (Account.signedIn).
         */
        fun read(env: Map<String, String>): LoginSettings? {
            val base = WhatwgUrl.origin(env["AUTH_URL"] ?: "") ?: return null
            fun get(name: String) = env[name] ?: ""
            val github = if (get("AUTH_GITHUB_ID") != "" && get("AUTH_GITHUB_SECRET") != "") OAuthClient(get("AUTH_GITHUB_ID"), get("AUTH_GITHUB_SECRET")) else null
            val sid = if (get("AUTH_SID_ISSUER") != "" && get("AUTH_SID_ID") != "" && get("AUTH_SID_SECRET") != "") {
                SIDConfig(get("AUTH_SID_ISSUER"), get("AUTH_SID_ID"), get("AUTH_SID_SECRET"))
            } else null
            return LoginSettings(
                origin = base.first,
                secret = get("BETTER_AUTH_SECRET").trim(),
                demoLogin = env["DEMO_LOGIN"] == "1",
                secure = base.second,
                localLogin = localLoginAllowed(env, base.first),
                github = github,
                sid = sid,
                cronSecret = get("CRON_SECRET"),
                cookieCacheSeconds = cookieCacheSeconds(get("COOKIE_CACHE_SECONDS")),
                nodeEnv = get("NODE_ENV"),
            )
        }

        /**
         * Whether the local login may be on, as localLoginAllowed of src/server/settings.ts with readLoginSettings's
         * VERCEL check: LOCAL_DEVELOPMENT_LOGIN is 1, this is not Vercel, and origin is plain http to this machine
         * (localhost, 127.0.0.1 or [::1]) or to a private IPv4 address that LOCAL_DEVELOPMENT_LAN_HOST names exactly.
         */
        fun localLoginAllowed(env: Map<String, String>, origin: String?): Boolean {
            if (origin == null || env["VERCEL"] == "1" || env["LOCAL_DEVELOPMENT_LOGIN"] != "1") return false
            val uri = try { URI(origin) } catch (_: Exception) { return false }
            if (uri.scheme != "http") return false
            val host = (uri.host ?: return false).lowercase().removePrefix("[").removeSuffix("]")
            if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
            val octets = host.split('.')
            if (octets.size != 4) return false
            val n = IntArray(4)
            for ((i, octet) in octets.withIndex()) {
                if (octet.isEmpty() || octet.length > 3 || (octet.length > 1 && octet[0] == '0') || octet.any { it !in '0'..'9' }) return false
                n[i] = octet.toInt()
                if (n[i] > 255) return false
            }
            val private = n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168)
            return private && env["LOCAL_DEVELOPMENT_LAN_HOST"] == host
        }
    }

    /** The session cookie's name (Sessions.cookieName). */
    val cookieName get() = Sessions.cookieName(secure)
}

/** The origin of an http or https URL as new URL(text).origin gives it, and whether it is https; null otherwise. */
object WhatwgUrl {
    fun origin(text: String): Pair<String, Boolean>? {
        val trimmed = text.trim { it <= ' ' }
        val uri = try { URI(trimmed) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase() ?: return null
        if (host.isEmpty()) return null
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
        return "$scheme://$host$port" to (scheme == "https")
    }
}

/** A signed-in user: sub is the account ID (typle_auth_users.id, the owner_id of the account's data). */
data class Session(val sub: String, val name: String, val image: String)

object Sessions {
    /**
     * The length of an HMAC-SHA256 in standard base64 with its padding, the only length better-call's getSignedCookie
     * accepts.
     */
    private const val SIGNATURE_LENGTH = 44

    /**
     * The name of Better Auth's session cookie: better-auth.session_token, with the __Secure- prefix when AUTH_URL is
     * HTTPS (createCookieGetter in better-auth's cookies).
     */
    fun cookieName(secure: Boolean) = if (secure) "__Secure-better-auth.session_token" else "better-auth.session_token"

    /**
     * The session token of a session cookie's value as the Cookie header carries it, as better-call's getSignedCookie
     * reads it: the value is URL-decoded (kept as it is when it cannot be), then split at its last "." into the token
     * and its signature, which must be the HMAC-SHA256 of the token under secret in standard base64. null for any other
     * value, and for an empty secret.
     */
    fun token(value: String, secret: String): String? {
        if (secret.isEmpty()) return null
        val bytes = percentDecode(value) ?: value.toByteArray(Charsets.UTF_8)
        val at = bytes.lastIndexOf('.'.code.toByte())
        if (at < 1) return null
        val token = bytes.copyOfRange(0, at)
        val signature = String(bytes.copyOfRange(at + 1, bytes.size), Charsets.ISO_8859_1)
        if (signature.length != SIGNATURE_LENGTH || !signature.endsWith("=")) return null
        val sent = try { Base64.getDecoder().decode(signature) } catch (_: IllegalArgumentException) { return null }
        if (!MessageDigest.isEqual(sent, mac(token, secret))) return null
        return String(token, Charsets.UTF_8)
    }

    /**
     * The cookie value Better Auth sets for token (signCookieValue): the token, ".", its signature, URL-encoded as
     * encodeURIComponent encodes it.
     */
    fun sign(token: String, secret: String): String {
        val bytes = token.toByteArray(Charsets.UTF_8)
        return encodeURIComponent(bytes + ".".toByteArray() + Base64.getEncoder().encode(mac(bytes, secret)))
    }

    private fun mac(token: ByteArray, secret: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")) }.doFinal(token)

    /** The bytes of text with its %XX escapes decoded (a "+" stays a "+"), or null when an escape is not two hex digits. */
    private fun percentDecode(text: String): ByteArray? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i]
            if (b != '%'.code.toByte()) {
                out.write(b.toInt())
                i++
                continue
            }
            if (i + 2 >= bytes.size) return null
            val high = Character.digit(bytes[i + 1].toInt().toChar(), 16)
            val low = Character.digit(bytes[i + 2].toInt().toChar(), 16)
            if (high < 0 || low < 0 || bytes[i + 1] < 0 || bytes[i + 2] < 0) return null
            out.write(high * 16 + low)
            i += 3
        }
        return out.toByteArray()
    }

    /** What JavaScript's encodeURIComponent escapes: every byte but A-Z a-z 0-9 - _ . ! ~ * ' ( ). */
    private fun encodeURIComponent(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val out = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code || "-_.!~*'()".indexOf(c.toChar()) >= 0) {
                out.append(c.toChar())
            } else {
                out.append('%').append(hex[c shr 4]).append(hex[c and 15])
            }
        }
        return out.toString()
    }
}
