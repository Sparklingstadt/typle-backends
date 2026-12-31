package typle.auth

import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.JsonWriter
import typle.lib.jsLower
import typle.lib.jsObject
import typle.lib.jsTrim
import typle.lib.isJsSpace
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// server/internal/auth/email.go: the login with an email address and a password, src/lib/emailLogin.ts,
// src/lib/returnPath.ts, the limits of src/server/limits.ts and the confirmation token of better-auth/dist/crypto/jwt.mjs.

/** ACCOUNT_PREFIX: what the account ID of this login starts with (email:<UUID>). */
const val EMAIL_ACCOUNT_PREFIX = "email:"
private const val PASSWORD_MIN = 10
private const val PASSWORD_MAX = 128

/** How long the link that confirms an address is valid (CONFIRM_SECONDS), and the one that sets a new password. */
val CONFIRM_LIFETIME: Duration = Duration.ofDays(1)
val RESET_LIFETIME: Duration = Duration.ofMinutes(30)

/** How long a login lasts, and one made with rememberMe false. */
val EMAIL_SESSION: Duration = Duration.ofDays(30)
val UNREMEMBERED_SESSION: Duration = Duration.ofDays(1)

/** isEmailAccount: whether an account is one of this login, the only ones with a password. */
fun isEmailAccount(id: String) = id.startsWith(EMAIL_ACCOUNT_PREFIX)

/** A fresh account ID: the prefix and a random UUID. */
fun newEmailAccountId() = "$EMAIL_ACCOUNT_PREFIX${UUID.randomUUID()}"

/** The cookie that names the account a browser signed up (signupCookie of src/server/emailLogin.ts), as long as its link is valid. */
fun signupCookie(secure: Boolean) =
    Cookie("${if (secure) "__Secure-" else ""}better-auth.signup", "/", CONFIRM_LIFETIME.seconds.toInt(), true, secure, "Lax")

/** realEmail: the address text stands for, trimmed and lower-cased; null when it has no form of an address or is under .invalid. */
fun realEmail(text: String): String? {
    val email = text.jsTrim().jsLower()
    val at = email.indexOf('@')
    val domain = email.substring(at + 1)
    val dot = domain.lastIndexOf('.')
    if (at < 1 || '@' in domain || dot < 1 || dot == domain.length - 1 || email.any(::isJsSpace) || email.length > 254 || email.endsWith(".invalid")) return null
    return email
}

private val zodEmailPattern =
    Regex("(?:[A-Za-z0-9_'+\\-]+\\.)*[A-Za-z0-9_'+\\-]*[A-Za-z0-9_+-]@(?:[A-Za-z0-9][A-Za-z0-9\\-]*\\.)+[A-Za-z]{2,}")

/** Whether z.email(), which Better Auth holds an address to, accepts text. */
fun zodEmail(text: String) = zodEmailPattern.matches(text)

/** Whether password is over PASSWORD_MAX, past which none is checked. */
fun passwordTooLong(password: String) = password.length > PASSWORD_MAX

private val symbol = Regex("[\\p{P}\\p{S}]")

/** passwordProblem: whether password may not be set as a new one. */
fun passwordProblem(password: String) = password.length < PASSWORD_MIN || passwordTooLong(password) ||
    password.none { it in 'a'..'z' || it in 'A'..'Z' } || password.none { it in '0'..'9' } || !symbol.containsMatchIn(password)

private const val HOME = "/home"

/** returnPath: value when it is a path of this site, written as new URL writes it, and /home otherwise. */
fun returnPath(value: String): String {
    if (!value.startsWith("/") || value.startsWith("//") || value.any { it <= '\u001f' || it == '\u007f' || it == '\\' }) return HOME
    val text = value.trimEnd(' ')
    val fragment = text.substringAfter('#', "")
    val query = text.substringBefore('#').substringAfter('?', "")
    val segments = ArrayList<String>()
    val parts = text.substringBefore('#').substringBefore('?').substring(1).split('/')
    for ((i, part) in parts.withIndex()) {
        when (part.lowercase().replace("%2e", ".")) {
            ".." -> {
                segments.removeLastOrNull()
                if (i == parts.size - 1) segments += ""
            }
            "." -> if (i == parts.size - 1) segments += ""
            else -> segments += percentEncode(part, "\"#<>?^`{} ")
        }
    }
    val path = "/" + segments.joinToString("/")
    if (path.startsWith("//")) return HOME
    return path + (if (query.isEmpty()) "" else "?" + percentEncode(query, "\"#<>' ")) +
        if (fragment.isEmpty()) "" else "#" + percentEncode(fragment, "\"<>` ")
}

/** Escapes the characters of set and those outside ASCII, as the URL standard's percent-encode sets do. */
private fun percentEncode(text: String, set: String): String {
    val out = StringBuilder()
    for (b in text.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 255
        if (c >= 0x7f || c.toChar() in set) out.append('%').append("%02X".format(c)) else out.append(c.toChar())
    }
    return out.toString()
}

/**
 * A limit of typle_auth_limits: max hits in window, after which the key is blocked for as long. reserve is how many of max
 * this caller leaves to the others that count on the same key.
 */
data class Limit(val key: String, val max: Int, val window: Duration, val reserve: Int = 0)

/** LIMITS of src/server/limits.ts. */
object EmailLimits {
    fun loginFailEmail(email: String) = Limit("login-fail:email:$email", 5, Duration.ofMinutes(15))
    fun loginFailIp(ip: String) = Limit("login-fail:ip:$ip", 30, Duration.ofMinutes(15))
    fun signupIp(ip: String) = Limit("signup:ip:$ip", 5, Duration.ofHours(1))
    fun mailTarget(email: String) = Limit("mail:target:$email", 3, Duration.ofHours(1))
    fun mailIp(ip: String) = Limit("mail:ip:$ip", 10, Duration.ofHours(1))

    /** Every mail the app sends in the UTC day of now. scope (TYPLE_MAIL_CAP_SCOPE) keeps the tests' apart. */
    fun mailDaily(scope: String, now: Instant) =
        Limit("mail:global:${if (scope.isEmpty()) "" else "$scope:"}${LocalDate.ofInstant(now, ZoneOffset.UTC)}", 80, Duration.ofDays(1))

    /** mailDaily as the weekly reports count on it, leaving 30 for confirming and resetting. */
    fun weeklyDaily(scope: String, now: Instant) = mailDaily(scope, now).copy(reserve = 30)
}

/**
 * clientIp of limits.ts: the client of a request as the limits per address know it, read from its X-Forwarded-For (its last
 * value; "unknown" without one). An IPv6 client is known by its /64. It is not clientIp of RateLimit.kt, Better Auth's
 * reading of the same header.
 */
fun limitIp(forwardedFor: String?): String {
    val last = (forwardedFor ?: "").split(',').map { it.jsTrim() }.lastOrNull { it.isNotEmpty() } ?: return "unknown"
    val g = ipv6Groups(last.substringBefore('%')) ?: return last
    if ((0..4).all { g[it] == 0 } && g[5] == 0xffff) return "${g[6] shr 8}.${g[6] and 255}.${g[7] shr 8}.${g[7] and 255}"
    return (0..3).joinToString(":") { g[it].toString(16) } + "::/64"
}

/** The JWT of the link that confirms an address. */
object ConfirmToken {
    private const val HEADER = """{"alg":"HS256"}"""

    /** The address and the account a token names. */
    data class Claims(val email: String, val userId: String)

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun decode(text: String): ByteArray? = try { Base64.getUrlDecoder().decode(text) } catch (_: IllegalArgumentException) { null }
    private fun mac(signed: String, secret: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }.doFinal(signed.toByteArray())

    /** createEmailVerificationToken for the account userId. */
    fun make(secret: String, email: String, userId: String, now: Instant): String {
        val issued = now.epochSecond
        val payload = JsonWriter.stringify(jsObject("email" to email, "userId" to userId, "iat" to issued, "exp" to issued + CONFIRM_LIFETIME.seconds))
        val signed = encode(HEADER.toByteArray()) + "." + encode(payload.toByteArray())
        return signed + "." + encode(mac(signed, secret))
    }

    /**
     * verifyJWT and confirmEmail's reading of its claims: those of a token signed under secret that has not ended at now;
     * null for any other. A token to change an address (updateTo) is none.
     */
    fun read(token: String, secret: String, now: Instant): Claims? {
        val parts = token.split('.')
        if (parts.size != 3 || secret.isEmpty()) return null
        val signature = decode(parts[2]) ?: return null
        if (!MessageDigest.isEqual(signature, mac("${parts[0]}.${parts[1]}", secret))) return null
        val (header, claims) = parts.take(2).map { part ->
            val bytes = decode(part) ?: return null
            try { JsonParser.parse(String(bytes, Charsets.UTF_8)) as? JsObject } catch (_: Exception) { null } ?: return null
        }
        if (header["alg"] != "HS256") return null
        // jose holds a token to its times only when it has them.
        val seconds = now.epochSecond.toDouble()
        if (claims.containsKey("exp") && (claims["exp"] as? Double ?: return null) <= seconds) return null
        if (claims.containsKey("nbf") && (claims["nbf"] as? Double ?: return null) > seconds) return null
        if (claims.containsKey("updateTo")) return null
        return Claims(claims["email"] as? String ?: return null, claims["userId"] as? String ?: return null)
    }
}
