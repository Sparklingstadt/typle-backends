package typle.auth

import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.JsonWriter
import typle.lib.jsNumber
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// server/internal/session/cache.go and cookies.go: the session_data cookie, Better Auth's cookie cache
// (session.cookieCache in src/server/betterAuth.ts), with which auth.api.getSession answers without the session row
// while the cookie lasts. typle-r uses the "compact" strategy (setCookieCache and decodeCookieCache of
// better-auth/dist/cookies/index.mjs, Better Auth 1.7.28):
//
//   base64url(JSON.stringify({ session: <payload>, expiresAt: <ms>, signature }))       without padding
//   <payload>  = { session: <session row>, user: <user row>, updatedAt: <ms>, version: "1" }
//   signature  = base64url(HMAC-SHA256(secret, JSON.stringify({ ...<payload>, expiresAt })))  without padding
//
// The rows are written as Better Auth's adapter gives them (transformOutput walks the table's fields in order, id last)
// with their dates as toISOString writes them. A value over 4 KB would be split into session_data.0, .1, ...
// (session-store.mjs); typle-r's rows are far smaller, so the value is written whole, and read whole or joined from
// its parts (getChunkedCookie).
//
// Reading follows decodeCookieCache itself rather than the Go port's raw bytes: the JSON is parsed by safeJSONParse
// (every string that looks like an ISO date revived as a Date) and the signature checked over JSON.stringify of what was
// parsed, which typle.lib.JsonWriter writes byte for byte as JSON.stringify does. For what Better Auth writes, that is
// the same bytes; it differs from the Go port only where Better Auth does (see CookieCacheTest).

/** A typle_auth_sessions row as the cookie cache holds it. */
data class SessionRow(
    val id: String,
    val token: String,
    val userId: String,
    val expiresAt: Instant,
    val createdAt: Instant,
    val updatedAt: Instant,
    val ipAddress: String?,
    val userAgent: String?,
)

/** A typle_auth_users row as the cookie cache holds it (parseUserOutput: every field of the user table). */
data class UserRow(
    val id: String,
    val name: String,
    val email: String,
    val emailVerified: Boolean,
    val image: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/**
 * What a session_data cookie holds: the session, its user, when it was written (ms since the epoch; 0 is "now" when
 * encoding) and the cache's version ("1", Better Auth's default; "" is "1" when encoding).
 */
data class CachePayload(val session: SessionRow, val user: UserRow, val updatedAt: Long = 0, val version: String = "")

/**
 * A session_data value that Better Auth's decodeCookieCache throws on rather than refuses (a character outside base64,
 * in the value or its signature). getSession then fails as a whole: typle-r's routes answer 503 databaseUnavailable.
 */
class CookieCacheUnreadable(message: String) : Exception(message)

object CookieCache {
    /**
     * The session_data value setCookieCache writes for p at now, lasting maxAgeSeconds (60 when it is not positive, as
     * `options.maxAge || 60`). An empty version is "1", and a zero updatedAt is now.
     */
    fun encode(p: CachePayload, secret: String, maxAgeSeconds: Int, now: Instant): String {
        val nowMs = now.toEpochMilli()
        val payload = JsObject().apply {
            putAll(rows(p))
            put("updatedAt", if (p.updatedAt == 0L) nowMs else p.updatedAt)
            put("version", p.version.ifEmpty { "1" })
        }
        val json = JsonWriter.stringify(payload)
        val expiresAt = nowMs + (if (maxAgeSeconds > 0) maxAgeSeconds else 60) * 1000L
        // JSON.stringify({ ...payload, expiresAt }): the payload's JSON with ,"expiresAt":<ms> before its closing brace.
        val signed = json.dropLast(1) + ",\"expiresAt\":$expiresAt}"
        val outer = "{\"session\":$json,\"expiresAt\":$expiresAt,\"signature\":\"${base64UrlNoPad(mac(secret, signed))}\"}"
        return base64UrlNoPad(outer.toByteArray(Charsets.UTF_8))
    }

    /**
     * The JSON that get-session answers with for p's session and user: {"session":<row>,"user":<row>}, the rows as the
     * cookie cache holds them (parseSessionOutput and parseUserOutput keep every field).
     */
    fun output(p: CachePayload): String = JsonWriter.stringify(rows(p))

    /** A user row as an answer of Better Auth has it (parseUserOutput). */
    fun userOutput(u: UserRow) = JsObject().apply {
        put("name", u.name)
        put("email", u.email)
        put("emailVerified", u.emailVerified)
        put("image", u.image)
        put("createdAt", isoString(u.createdAt.toEpochMilli()))
        put("updatedAt", isoString(u.updatedAt.toEpochMilli()))
        put("id", u.id)
    }

    /** "session" and "user", each row's fields in the order the adapter gives them. */
    private fun rows(p: CachePayload): JsObject {
        val s = p.session
        return JsObject().apply {
            put("session", JsObject().apply {
                put("expiresAt", isoString(s.expiresAt.toEpochMilli()))
                put("token", s.token)
                put("createdAt", isoString(s.createdAt.toEpochMilli()))
                put("updatedAt", isoString(s.updatedAt.toEpochMilli()))
                put("ipAddress", s.ipAddress)
                put("userAgent", s.userAgent)
                put("userId", s.userId)
                put("id", s.id)
            })
            put("user", userOutput(p.user))
        }
    }

    /**
     * A session_data value (already URL-decoded, as getChunkedCookie gives it) read as getSession uses it:
     * decodeCookieCache (base64url, the compact JSON, its signature under secret and the payload's schema), then the
     * cache's version, the cache's end and the session's end, each over once before now (expiresAt < now). Whether the
     * cache is of the session the session_token cookie names is the caller's to check. null for any value Better Auth
     * would not answer from, and for an empty secret; CookieCacheUnreadable where decodeCookieCache throws.
     */
    fun decode(value: String, secret: String, now: Instant): CachePayload? {
        if (secret.isEmpty() || value.isEmpty()) return null
        // binary.decode: TextDecoder's UTF-8, which replaces what is not UTF-8 and drops a leading BOM.
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE).decode(ByteBuffer.wrap(base64Decode(value))).toString().removePrefix("﻿")
        // safeJSONParse, then parseCompactCookieCache: session an object, expiresAt a number, signature a string.
        val parsed = try { revive(JsonParser.parse(text)) } catch (_: Exception) { return null }
        val outer = parsed as? JsObject ?: return null
        val session = outer["session"] as? JsObject ?: return null
        val expiresAt = (outer["expiresAt"] as? Double)?.takeIf { it.isFinite() } ?: return null
        val signature = outer["signature"] as? String ?: return null
        val signed = JsonWriter.stringify(plain(JsObject(session).apply { put("expiresAt", expiresAt) }))
        if (!MessageDigest.isEqual(base64Decode(signature), mac(secret, signed))) return null
        val p = payload(session, now) ?: return null
        // getSession: a cache of another version, or one whose own end or whose session's end has passed, is not used.
        val nowMs = now.toEpochMilli()
        if (p.version != "1" || expiresAt < nowMs || p.session.expiresAt.toEpochMilli() < nowMs) return null
        return p
    }

    /**
     * The payload as parseCookieCachePayload checks it (cookies/cache.mjs, with the session and user schemas of
     * @better-auth/core/db): the updatedAt number and an optional version string; the session's id, token and
     * expiresAt, its userId (which must be there) coerced to a string, its dates (now when left out) and its nullish
     * ipAddress and userAgent; the user's id, name, email (lower-cased), emailVerified (false when left out), nullish
     * image and dates. Dates are
     * the revived ones; a string where a date is wanted, or a date where a string is, is refused. Other fields are
     * allowed.
     */
    private fun payload(fields: JsObject, now: Instant): CachePayload? {
        val updatedAt = (fields["updatedAt"] as? Double)?.takeIf { it.isFinite() } ?: return null
        val version = if (fields.containsKey("version")) fields["version"] as? String ?: return null else ""
        val s = fields["session"] as? JsObject ?: return null
        val u = fields["user"] as? JsObject ?: return null
        val ipAddress = nullish(s, "ipAddress")
        val userAgent = nullish(s, "userAgent")
        val image = nullish(u, "image")
        if (ipAddress === Refused || userAgent === Refused || image === Refused) return null
        val session = SessionRow(
            id = s["id"] as? String ?: return null,
            token = s["token"] as? String ?: return null,
            userId = coerceString(s, "userId") ?: return null,
            expiresAt = (s["expiresAt"] as? Revived)?.instant ?: return null,
            createdAt = optionalDate(s, "createdAt", now) ?: return null,
            updatedAt = optionalDate(s, "updatedAt", now) ?: return null,
            ipAddress = ipAddress as String?,
            userAgent = userAgent as String?,
        )
        val emailVerified = if (u.containsKey("emailVerified")) u["emailVerified"] as? Boolean ?: return null else false
        val user = UserRow(
            id = u["id"] as? String ?: return null,
            name = u["name"] as? String ?: return null,
            email = (u["email"] as? String ?: return null).lowercase(),
            emailVerified = emailVerified,
            image = image as String?,
            createdAt = optionalDate(u, "createdAt", now) ?: return null,
            updatedAt = optionalDate(u, "updatedAt", now) ?: return null,
        )
        // session.version || "1"
        return CachePayload(session, user, updatedAt.toLong(), version.ifEmpty { "1" })
    }

    /** A field the schema refuses. */
    private object Refused

    /** z.string().nullish(): null when it is null or left out, the string, or Refused. */
    private fun nullish(fields: JsObject, key: String): Any? = when (val v = fields[key]) {
        null, is String -> v
        else -> Refused
    }

    /** z.date().default(() => new Date()): left out is now; otherwise a revived date. */
    private fun optionalDate(fields: JsObject, key: String, now: Instant): Instant? =
        if (!fields.containsKey(key)) Instant.ofEpochMilli(now.toEpochMilli()) else (fields[key] as? Revived)?.instant

    /**
     * z.coerce.string() as a member of z.object: a key left out is refused (zod's object asks a value of every key whose
     * schema is not optional, before coercing), and String(value) of what JSON can hold as a plain value. An object, an
     * array or a date is refused: String() of a Date depends on the time zone, and Better Auth never writes one there.
     */
    private fun coerceString(fields: JsObject, key: String): String? {
        if (!fields.containsKey(key)) return null
        return when (val v = fields[key]) {
            null -> "null"
            is String -> v
            is Boolean -> v.toString()
            is Double -> jsNumber(v)
            else -> null
        }
    }

    /** A string that safeJSONParse revived as a Date: its time, written back as toISOString writes it. */
    private class Revived(val millis: Long) {
        val instant: Instant get() = Instant.ofEpochMilli(millis)
    }

    /** reviveDate applied to every value, as JSON.parse's reviver in safeJSONParse does. */
    private fun revive(value: Any?): Any? = when (value) {
        is String -> isoMillis(value)?.let(::Revived) ?: value
        is JsObject -> JsObject().also { out -> for ((k, v) in value) out[k] = revive(v) }
        is JsArray -> JsArray().also { out -> for (v in value) out.add(revive(v)) }
        else -> value
    }

    /** The parsed value as JSON.stringify sees it: a Date is its toISOString. */
    private fun plain(value: Any?): Any? = when (value) {
        is Revived -> isoString(value.millis)
        is JsObject -> JsObject().also { out -> for ((k, v) in value) out[k] = plain(v) }
        is JsArray -> JsArray().also { out -> for (v in value) out.add(plain(v)) }
        else -> value
    }

    /** iso8601Regex of @better-auth/core/utils/json: the strings safeJSONParse revives as dates. */
    private val isoDate = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?Z$""")

    /**
     * The time of a string that reviveDate turns into a Date: one that matches iso8601Regex and that new Date() reads
     * as V8 does (month 1-12, day 1-31 running over into the next month, 24:00:00 the next day's midnight, the fraction
     * cut to milliseconds); null for any other.
     */
    private fun isoMillis(text: String): Long? {
        val m = isoDate.matchEntire(text) ?: return null
        val n = m.groupValues.subList(1, 7).map(String::toInt)
        val year = n[0]
        val month = n[1]
        val day = n[2]
        val hour = n[3]
        val minute = n[4]
        val second = n[5]
        val fraction = m.groupValues[7]
        if (month !in 1..12 || day !in 1..31 || hour !in 0..24 || minute !in 0..59 || second !in 0..59) return null
        if (hour == 24 && (minute != 0 || second != 0 || fraction.any { it != '0' })) return null
        val millis = (fraction + "00").take(3).toInt()
        val days = LocalDate.of(year, month, 1).toEpochDay() + day - 1
        return days * 86_400_000L + hour * 3_600_000L + minute * 60_000L + second * 1000L + millis
    }

    /** Date.prototype.toISOString: UTC to the millisecond, the year with six digits and a sign outside 0-9999. */
    fun isoString(millis: Long): String {
        val t = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC)
        val year = if (t.year in 0..9999) "%04d".format(t.year) else (if (t.year < 0) "-" else "+") + "%06d".format(Math.abs(t.year))
        return "%s-%02d-%02dT%02d:%02d:%02d.%03dZ".format(year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second, t.nano / 1_000_000)
    }

    /**
     * base64Url.decode (and base64.decode) of @better-auth/utils: up to the first "=", in the URL alphabet when the text
     * has a "-" or "_" and in the standard one otherwise, the bits left over dropped; any other character throws.
     */
    private fun base64Decode(text: String): ByteArray {
        val alphabet = if (text.contains('-') || text.contains('_')) URL_ALPHABET else STANDARD_ALPHABET
        val out = ByteArrayOutputStream(text.length * 3 / 4)
        var buffer = 0
        var bits = 0
        var i = 0
        while (i < text.length) {
            val code = text.codePointAt(i)
            i += Character.charCount(code)
            if (code == '='.code) break
            val value = if (code < 128) alphabet.indexOf(code.toChar()) else -1
            if (value < 0) throw CookieCacheUnreadable("Invalid Base64 character: ${String(Character.toChars(code))}")
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 255)
            }
        }
        return out.toByteArray()
    }

    private const val STANDARD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private fun base64UrlNoPad(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun mac(secret: String, data: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256")) }
            .doFinal(data.toByteArray(Charsets.UTF_8))
}

/**
 * The session_data value of a request, as getChunkedCookie (cookies/session-store.mjs) reads it: the cookie of that name
 * when it is not empty, read from cookies (by name, raw: better-call's parseCookies, as ctx.getCookie reads them) and
 * URL-decoded (tryDecode); otherwise its parts name.0, name.1, ... (parseCookieChunkIndex) of the Cookie header, read by
 * Better Auth's own parseCookies (parseAuthCookies), joined in their order. null when there is neither, or no header.
 */
fun readChunkedCookie(header: String?, cookies: Map<String, String>, name: String): String? {
    cookies[name]?.let(::tryDecode)?.takeIf { it.isNotEmpty() }?.let { return it }
    if (header.isNullOrEmpty()) return null
    val parts = parseAuthCookies(header).mapNotNull { (key, value) -> chunkIndex(name, key)?.let { it to value } }
    if (parts.isEmpty()) return null
    return parts.sortedBy { it.first }.joinToString("") { it.second }.ifEmpty { null }
}

/**
 * The names of the Cookie header's cookies that are the cookie name or one of its parts (readExistingChunks of
 * session-store.mjs), in the header's order as parseAuthCookies keeps it: what the session store's chunk() and clean()
 * remove.
 */
fun chunkedCookieNames(header: String?, name: String): List<String> =
    parseAuthCookies(header ?: "").keys.filter { it == name || chunkIndex(name, it) != null }

/** cookieNameRegex of cookies/cookie-utils.mjs: RFC 7230's token characters. */
private val cookieNameRegex = Regex("^[\\x21\\x23-\\x27\\x2A\\x2B\\x2D\\x2E\\x30-\\x39\\x41-\\x5A\\x5E\\x5F\\x60\\x61-\\x7A\\x7C\\x7E]+$")

/** cookieValueRegex: RFC 6265's cookie-octets, with space and comma. */
private val cookieValueRegex = Regex("^[\\x20\\x21\\x23-\\x3A\\x3C-\\x5B\\x5D-\\x7E]*$")

/**
 * parseCookies of better-auth/dist/cookies/cookie-utils.mjs (not better-call's): nothing for a header shorter than 2
 * characters; each ";"-separated pair with an "=", its name and value trimmed of spaces and tabs only, the value unquoted
 * when it starts and ends with a double quote, kept only when the name and value match cookieNameRegex and
 * cookieValueRegex, and URL-decoded (tryDecode). The last of a name wins, in the place of its first.
 */
fun parseAuthCookies(header: String): LinkedHashMap<String, String> {
    val cookies = LinkedHashMap<String, String>()
    if (header.length < 2) return cookies
    for (chunk in header.split(';')) {
        val eq = chunk.indexOf('=')
        if (eq < 0) continue
        val key = trimOws(chunk.substring(0, eq))
        var value = trimOws(chunk.substring(eq + 1))
        if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) value = value.substring(1, value.length - 1)
        if (cookieNameRegex.matches(key) && cookieValueRegex.matches(value)) cookies[key] = tryDecode(value)
    }
    return cookies
}

/** trimOWS: spaces and horizontal tabs off both ends, nothing else. */
private fun trimOws(text: String) = text.trim(' ', '\t')

/** parseCookieChunkIndex: the n of "<name>.<n>", n a safe integer written as String(n) writes it. */
private fun chunkIndex(name: String, key: String): Long? {
    if (!key.startsWith("$name.")) return null
    val suffix = key.substring(name.length + 1)
    if (suffix.isEmpty() || suffix.length > 16 || suffix.any { it !in '0'..'9' } || (suffix.length > 1 && suffix[0] == '0')) return null
    return suffix.toLong().takeIf { it <= 9007199254740991L }
}

/** better-call's tryDecode: decodeURIComponent when the text has a "%", the text itself when that throws. */
fun tryDecode(text: String): String {
    if (!text.contains('%')) return text
    val out = StringBuilder()
    val run = ByteArrayOutputStream()
    var i = 0
    fun flush(): Boolean {
        if (run.size() == 0) return true
        try {
            out.append(Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(run.toByteArray())))
        } catch (_: CharacterCodingException) {
            return false
        }
        run.reset()
        return true
    }
    while (i < text.length) {
        val c = text[i]
        if (c != '%') {
            if (!flush()) return text
            out.append(c)
            i++
            continue
        }
        if (i + 2 >= text.length) return text
        val high = Character.digit(text[i + 1], 16)
        val low = Character.digit(text[i + 2], 16)
        if (high < 0 || low < 0 || text[i + 1].code > 127 || text[i + 2].code > 127) return text
        run.write(high * 16 + low)
        i += 3
    }
    return if (flush()) out.toString() else text
}

/**
 * One of Better Auth's cookies with its attributes, as getCookies of better-auth/dist/cookies/index.mjs makes them for
 * typle-r's settings (src/server/betterAuth.ts): Path=/, HttpOnly, SameSite=Lax, and Secure with the __Secure- prefix
 * when AUTH_URL is HTTPS. maxAge is null for a cookie of the browser's session.
 */
data class Cookie(
    val name: String,
    val path: String,
    val maxAge: Int?,
    val httpOnly: Boolean,
    val secure: Boolean,
    val sameSite: String,
)

/**
 * Better Auth's session_token cookie (30 days, typle-r's session.expiresIn), its session_data cookie (the cookie cache,
 * cacheSeconds: session.cookieCache.maxAge, COOKIE_CACHE_SECONDS) and its dont_remember cookie (no Max-Age).
 */
data class AuthCookies(val token: Cookie, val data: Cookie, val dontRemember: Cookie) {
    companion object {
        /** typle-r's session.expiresIn (MONTH_SECONDS): a login lasts 30 days, and so does its cookie. */
        const val SESSION_SECONDS = 30 * 24 * 60 * 60

        fun of(secure: Boolean, cacheSeconds: Int): AuthCookies {
            val prefix = if (secure) "__Secure-" else ""
            fun cookie(name: String, maxAge: Int?) = Cookie("${prefix}better-auth.$name", "/", maxAge, true, secure, "Lax")
            return AuthCookies(cookie("session_token", SESSION_SECONDS), cookie("session_data", cacheSeconds), cookie("dont_remember", null))
        }
    }
}

/**
 * The Set-Cookie value that sets c to value, as better-call's serializeCookieValue writes it: Max-Age, Path, HttpOnly,
 * Secure, SameSite in that order. value is written as it is: it must already be what the cookie carries (Sessions.sign's
 * value, or a session_data value, which is base64url and so the same once encodeURIComponent has seen it).
 */
fun setCookie(c: Cookie, value: String): String = serialize(c, value, c.maxAge)

/** The Set-Cookie value that removes c, as expireCookie writes it: empty, with Max-Age=0 and its attributes. */
fun expireCookie(c: Cookie): String = serialize(c, "", 0)

private fun serialize(c: Cookie, value: String, maxAge: Int?): String {
    val s = StringBuilder("${c.name}=$value")
    if (maxAge != null && maxAge >= 0) s.append("; Max-Age=").append(maxAge)
    if (c.path.isNotEmpty()) s.append("; Path=").append(c.path)
    if (c.httpOnly) s.append("; HttpOnly")
    if (c.secure) s.append("; Secure")
    if (c.sameSite.isNotEmpty()) s.append("; SameSite=").append(c.sameSite)
    return s.toString()
}
