package typle.auth

import typle.lib.jsTrim
import java.time.Duration
import java.time.Instant

// server/internal/auth/ratelimit.go: Better Auth's rate limiter with the in-memory storage
// (better-auth/dist/api/rate-limiter/index.mjs) with typle-r's customRules (src/server/betterAuth.ts), and getIP of
// @better-auth/core/dist/utils/ip.mjs.

/** The verdict on one request: allowed, or refused with the seconds to wait (X-Retry-After). */
data class Decision(val allowed: Boolean, val retryAfter: Int = 0)

private data class Rule(val window: Int, val max: Int)

private class Entry(val count: Int, val lastRequest: Instant)

/** MEMORY_STORE_MAX_ENTRIES: past it the oldest-made entries go. */
private const val MAX_ENTRIES = 100_000

/** The address of the shared bucket a path has when no client address could be read (NO_TRUSTED_IP_KEY). */
private const val NO_TRUSTED_IP = "no-trusted-ip"

/**
 * The rule of a path (the URL's path below /api/auth, as normalizePathname gives it): the default of 100 requests in 10 s,
 * then each special rule that Better Auth has (getDefaultSpecialRules, the first that matches), then typle-r's custom
 * rule of the exact path.
 */
private fun ruleFor(path: String): Rule {
    var rule = Rule(10, 100)
    when {
        path.startsWith("/sign-in") || path.startsWith("/sign-up") || path.startsWith("/change-password") ||
            path.startsWith("/change-email") -> rule = Rule(10, 3)
        path == "/request-password-reset" || path == "/send-verification-email" || path.startsWith("/forget-password") ||
            path == "/email-otp/send-verification-otp" || path == "/email-otp/request-password-reset" -> rule = Rule(60, 3)
    }
    when (path) {
        "/sign-in/social" -> rule = Rule(60, 100)
        "/sign-in/demo" -> rule = Rule(60, 20)
        "/get-session" -> rule = Rule(10, 1000)
        // Only a ceiling: the email login has limits of its own in the database (EmailLogin.kt).
        "/sign-in/email", "/sign-up/email", "/send-verification-email", "/confirm-email", "/request-password-reset", "/reset-password",
        "/change-password" -> rule = Rule(60, 30)
    }
    return rule
}

/**
 * Counts per client address and path. Handlers run on many threads, so every use of the map is under the lock; the clock
 * is injected for the tests.
 */
class Limiter(private val now: () -> Instant) {
    // Insertion-ordered like a JavaScript Map: replacing an entry keeps its place, so the oldest-made go first.
    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Counts a request of ip (clientIp; "" when there is none) to path (below /api/auth, without a trailing slash) and
     * says whether it may go on. As in decideConsume, each allowed request moves the window's start to now, a refused one
     * does not.
     */
    @Synchronized
    fun allow(path: String, ip: String): Decision {
        val key = "${ip.ifEmpty { NO_TRUSTED_IP }}|$path"
        val rule = ruleFor(path)
        val window = Duration.ofSeconds(rule.window.toLong())
        val at = now()
        prune(at)
        val e = entries[key]
        if (e == null || Duration.between(e.lastRequest, at) >= window) {
            entries[key] = Entry(1, at)
            return Decision(true)
        }
        if (e.count >= rule.max) {
            val nanos = Duration.between(at, e.lastRequest.plus(window)).toNanos()
            return Decision(false, ((nanos + 999_999_999L) / 1_000_000_000L).toInt())
        }
        entries[key] = Entry(e.count + 1, at)
        return Decision(true)
    }

    /**
     * Keeps the map from growing without end, as pruneMemoryStore does: past MAX_ENTRIES the entries whose window is over go,
     * then others. (An entry whose window is over counts as none, so dropping it changes no answer.)
     */
    private fun prune(at: Instant) {
        if (entries.size <= MAX_ENTRIES) return
        entries.entries.removeIf { (key, e) ->
            Duration.between(e.lastRequest, at) >= Duration.ofSeconds(ruleFor(key.substringAfter('|')).window.toLong())
        }
        val it = entries.entries.iterator()
        while (entries.size > MAX_ENTRIES && it.hasNext()) {
            it.next()
            it.remove()
        }
    }
}

private val ipv4Octet = "(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])"

/** z.ipv4()'s pattern: four decimal octets without leading zeros. */
private val ipv4Pattern = Regex("^(?:$ipv4Octet\\.){3}$ipv4Octet$")

/**
 * The eight 16-bit groups of an IPv6 address as z.ipv6() accepts it (hex digits, colons and dots only, then the URL
 * parser's rules: groups of 1 to 4 hex digits, at most one "::" standing for zeros, and a dotted IPv4 tail counting for
 * two groups); null for anything else, a zone ("%eth0") and brackets among them.
 */
internal fun ipv6Groups(text: String): IntArray? {
    if (text.isEmpty() || text.any { !(it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.') }) return null
    val halves = text.split("::")
    if (halves.size > 2) return null
    fun side(part: String, last: Boolean): List<Int>? {
        if (part.isEmpty()) return emptyList()
        val out = ArrayList<Int>()
        val pieces = part.split(':')
        for ((i, piece) in pieces.withIndex()) {
            if (piece.contains('.')) {
                // A dotted tail is the last thing of the address.
                if (!(last && i == pieces.size - 1) || !ipv4Pattern.matches(piece)) return null
                val octets = piece.split('.').map { it.toInt() }
                out += octets[0] * 256 + octets[1]
                out += octets[2] * 256 + octets[3]
            } else {
                if (piece.isEmpty() || piece.length > 4) return null
                out += piece.toInt(16)
            }
        }
        return out
    }
    val groups = IntArray(8)
    if (halves.size == 1) {
        val all = side(text, true) ?: return null
        if (all.size != 8) return null
        all.forEachIndexed { i, g -> groups[i] = g }
        return groups
    }
    // "a::b": the left side is not the last thing of the address, so it has no dotted tail.
    val left = side(halves[0], false) ?: return null
    val right = side(halves[1], true) ?: return null
    if (left.size + right.size > 7) return null
    left.forEachIndexed { i, g -> groups[i] = g }
    right.forEachIndexed { i, g -> groups[8 - right.size + i] = g }
    return groups
}

/**
 * The address getIP of @better-auth/core/dist/utils/ip.mjs reads from an X-Forwarded-For value when no trusted proxy is
 * set: only a value of one valid address is trusted (a chain may be forged at its left), written as normalizeIP does (an
 * IPv4-mapped IPv6 address as IPv4, other IPv6 addresses in full, to their /64). "" when there is none.
 */
fun clientIp(forwardedFor: String?): String {
    val ips = (forwardedFor ?: "").split(',').map { it.jsTrim() }.filter { it.isNotEmpty() }
    if (ips.size != 1) return ""
    val ip = ips[0]
    if (ipv4Pattern.matches(ip)) return ip
    val g = ipv6Groups(ip) ?: return ""
    if ((0..4).all { g[it] == 0 } && g[5] == 0xffff) return "${g[6] shr 8}.${g[6] and 255}.${g[7] shr 8}.${g[7] and 255}"
    // The /64 subnet: the last four groups are zeros.
    return (0 until 8).joinToString(":") { (if (it < 4) g[it] else 0).toString(16).padStart(4, '0') }
}
