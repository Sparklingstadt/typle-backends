package typle.auth

import java.io.ByteArrayOutputStream

// The URLs originCheckMiddleware looks at (better-auth/dist/api/middlewares/origin-check.mjs and
// better-auth/dist/auth/trusted-origins.mjs), with typle-r's one trusted origin (AUTH_URL's, trustedOrigins in
// src/server/betterAuth.ts), and the query as better-call reads it (URLSearchParams). Go's auth_body.go reads these with
// net/url; this follows the URL standard as new URL() does, so that what Node reads as the same origin is the same here.

/** CONTROL_CHARACTER_PATTERN of trusted-origins.mjs: U+0000 to U+001F and U+007F to U+009F. */
private fun isControl(c: Char) = c <= '\u001f' || c in '\u007f'..'\u009f'

/**
 * isSafeRelativeURL: a path from the root that no browser or router could read as another host (not //, no backslash,
 * no control character, no encoded / or \ before the query). Such a path always resolves to the same origin, which is
 * the rest of its check.
 */
fun safeRelativeUrl(value: String): Boolean {
    if (!value.startsWith("/") || value.startsWith("//") || value.contains('\\') || value.any(::isControl)) return false
    val end = value.indexOfFirst { it == '?' || it == '#' }
    val path = (if (end < 0) value else value.substring(0, end)).lowercase()
    return !path.contains("%2f") && !path.contains("%5c")
}

/**
 * isTrustedOrigin(url, { allowRelativePaths }) with trustedOrigin the only trusted origin (matchesOriginPattern without a
 * wildcard): a text starting with / is a safe path of this site (only when relative paths are allowed); any other must be
 * a URL whose origin is trustedOrigin (a URL of another scheme never is).
 */
fun trustedUrl(url: String, trustedOrigin: String, allowRelativePaths: Boolean): Boolean {
    if (url.startsWith("/")) return allowRelativePaths && safeRelativeUrl(url)
    return urlOrigin(url) == trustedOrigin
}

/**
 * new URL(raw).origin for an http or https URL, as the URL standard's basic parser reads it without a base: the leading
 * and trailing C0 controls and spaces and every tab and newline dropped, any slashes or backslashes after the scheme taken
 * as the two before the host, the userinfo up to the last @ dropped, the host percent-decoded (refused when it is not
 * ASCII) and lower case, an IPv4 address in any of its forms written as four decimals, and the default port left out.
 * null for a text that is no such URL. An IPv6 host is checked but kept as written (lower case), so one written otherwise than the standard
 * writes it is never the same origin as its usual form: it can only be refused where Node would accept, never the reverse.
 */
fun urlOrigin(raw: String): String? {
    val text = raw.trim { it <= ' ' }.filter { it != '\t' && it != '\n' && it != '\r' }
    val colon = text.indexOf(':')
    if (colon <= 0 || !text[0].isAsciiLetter() || text.substring(0, colon).any { !it.isAsciiLetter() && it !in '0'..'9' && it !in "+-." }) return null
    val scheme = text.substring(0, colon).lowercase()
    if (scheme != "http" && scheme != "https") return null
    val rest = text.substring(colon + 1).trimStart('/', '\\')
    val end = rest.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
    var authority = if (end < 0) rest else rest.substring(0, end)
    val at = authority.lastIndexOf('@')
    if (at >= 0) authority = authority.substring(at + 1)
    val hostText: String
    val portText: String?
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close < 0) return null
        hostText = authority.substring(0, close + 1)
        val after = authority.substring(close + 1)
        portText = when {
            after.isEmpty() -> null
            after.startsWith(":") -> after.substring(1)
            else -> return null
        }
    } else {
        val c = authority.indexOf(':')
        hostText = if (c < 0) authority else authority.substring(0, c)
        portText = if (c < 0) null else authority.substring(c + 1)
    }
    if (hostText.isEmpty()) return null
    val host = parseHost(hostText) ?: return null
    var port: Int? = null
    if (!portText.isNullOrEmpty()) {
        if (portText.any { it !in '0'..'9' }) return null
        val digits = portText.trimStart('0').ifEmpty { "0" }
        if (digits.length > 5 || digits.toInt() > 65535) return null
        port = digits.toInt()
    }
    val defaultPort = if (scheme == "https") 443 else 80
    return "$scheme://$host" + if (port == null || port == defaultPort) "" else ":$port"
}

private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

/** The forbidden domain code points of the URL standard besides the C0 controls, space and DEL. */
private const val FORBIDDEN_DOMAIN = "#/:<>?@[\\]^|%"

/** The host parser for a special URL: an IPv6 address in brackets, or a domain (an IPv4 address when it ends in a number). */
private fun parseHost(text: String): String? {
    if (text.startsWith("[")) {
        if (!text.endsWith("]")) return null
        val inner = text.substring(1, text.length - 1).lowercase()
        if (inner.isEmpty() || inner.any { it !in "0123456789abcdef:." }) return null
        return "[$inner]"
    }
    val decoded = String(percentDecode(text), Charsets.UTF_8)
    // A host that is not ASCII is refused: the JDK's IDN is IDNA2003 (nameprep maps U+200C, U+200D and U+1806 to nothing,
    // ß to ss, ς to σ), not the URL standard's UTS 46, so it could read a host Node refuses or reads otherwise as the
    // trusted one. typle-r's trusted origin is ASCII, so this only refuses what Node might accept, never the reverse.
    if (decoded.any { it.code > 127 }) return null
    val ascii = decoded.lowercase()
    if (ascii.isEmpty() || ascii.any { it <= ' ' || it == '\u007f' || it in FORBIDDEN_DOMAIN }) return null
    return if (endsInANumber(ascii)) ipv4(ascii) else ascii
}

/** The labels of a host, without the empty one after a trailing dot. */
private fun labels(host: String): List<String> = host.split('.').let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }

/** The URL standard's "ends in a number": the last label is digits, or an IPv4 number (0x hex, 0 octal). */
private fun endsInANumber(host: String): Boolean {
    val last = labels(host).last()
    return last.isNotEmpty() && (last.all { it in '0'..'9' } || ipv4Number(last) != null)
}

/** An IPv4 number: 0x... in hex (empty is 0), 0... in octal, otherwise decimal; null when it is none. */
private fun ipv4Number(part: String): Long? {
    if (part.isEmpty()) return null
    var digits = part
    var radix = 10
    if (digits.length >= 2 && (digits.startsWith("0x") || digits.startsWith("0X"))) {
        digits = digits.substring(2)
        radix = 16
    } else if (digits.length >= 2 && digits.startsWith("0")) {
        digits = digits.substring(1)
        radix = 8
    }
    if (digits.isEmpty()) return 0
    if (digits.any { Character.digit(it, radix) < 0 || it.code > 127 }) return null
    return digits.toBigInteger(radix).min(java.math.BigInteger.valueOf(1L shl 40)).toLong()
}

/** The IPv4 parser: up to four numbers, each but the last below 256, written back as four decimals. */
private fun ipv4(host: String): String? {
    val parts = labels(host)
    if (parts.size > 4) return null
    val numbers = parts.map { ipv4Number(it) ?: return null }
    if (numbers.dropLast(1).any { it > 255 }) return null
    if (numbers.last() >= 1L shl (8 * (5 - numbers.size))) return null
    var address = numbers.last()
    for ((i, n) in numbers.dropLast(1).withIndex()) address += n shl (8 * (3 - i))
    return (3 downTo 0).joinToString(".") { ((address shr (8 * it)) and 255).toString() }
}

/** The bytes of text (as UTF-8) with its %XX escapes decoded; an escape that is not two hex digits stays as written. */
private fun percentDecode(text: String): ByteArray {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val out = ByteArrayOutputStream(bytes.size)
    var i = 0
    while (i < bytes.size) {
        val b = bytes[i].toInt() and 255
        if (b == '%'.code && i + 2 < bytes.size) {
            val high = Character.digit(bytes[i + 1].toInt() and 255, 16)
            val low = Character.digit(bytes[i + 2].toInt() and 255, 16)
            if (high >= 0 && low >= 0 && bytes[i + 1] >= 0 && bytes[i + 2] >= 0) {
                out.write(high * 16 + low)
                i += 3
                continue
            }
        }
        out.write(b)
        i++
    }
    return out.toByteArray()
}

/**
 * A name or value of application/x-www-form-urlencoded, as URLSearchParams decodes it: "+" is a space, %XX escapes are
 * bytes (one that is not two hex digits stays as written), and the bytes are read as UTF-8 with U+FFFD for what is not.
 */
fun decodeFormComponent(text: String): String = String(percentDecode(text.replace('+', ' ')), Charsets.UTF_8)

/** The values of name in a raw query (without its "?"), as URLSearchParams lists them, in order. */
fun queryValues(rawQuery: String, name: String): List<String> = rawQuery.split('&').filter { it.isNotEmpty() }.mapNotNull { pair ->
    val eq = pair.indexOf('=')
    val key = if (eq < 0) pair else pair.substring(0, eq)
    if (decodeFormComponent(key) != name) null else decodeFormComponent(if (eq < 0) "" else pair.substring(eq + 1))
}
