package typle.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.concurrent.Semaphore
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// server/internal/password/password.go: the passwords of the email login, hashed and checked as Better Auth does
// (@better-auth/utils/password): scrypt with N 16384, r 16, p 1 and 64 bytes, written as "<salt in hex>:<key in hex>". The
// salt goes into scrypt as its hex text, and the password in its NFKC form.

object Password {
    private const val N = 16384
    private const val R = 16
    private const val KEY_LENGTH = 64
    private const val WORDS = 32 * R

    /** Bounds the hashes made at once: each needs 32 MB (128 * N * r) and a core. It is the size of libuv's thread pool. */
    private val slots = Semaphore(4)
    private val random = SecureRandom()

    /** A stored hash that is not of this form, for which Better Auth throws. */
    class InvalidHash : Exception("password: invalid password hash")

    /** hashPassword: the hash of password under a new random salt. */
    fun hash(password: String): String {
        val salt = hex(ByteArray(16).also(random::nextBytes))
        return "$salt:${hex(key(password, salt))}"
    }

    /** verifyPassword: whether password is the one hash was made of. */
    fun verify(hash: String, password: String): Boolean {
        val parts = hash.split(':')
        if (parts.size < 2 || parts[0].isEmpty() || parts[1].isEmpty()) throw InvalidHash()
        return MessageDigest.isEqual(hex(key(password, parts[0])).toByteArray(), parts[1].toByteArray())
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun key(password: String, salt: String): ByteArray {
        slots.acquire()
        try {
            return scrypt(Normalizer.normalize(password, Normalizer.Form.NFKC).toByteArray(Charsets.UTF_8), salt.toByteArray(Charsets.UTF_8))
        } finally {
            slots.release()
        }
    }

    /** PBKDF2-HMAC-SHA256 with one iteration, all that scrypt asks of it. (The JDK's own takes no salt or password as bytes of any length.) */
    private fun pbkdf2(password: ByteArray, salt: ByteArray, length: Int): ByteArray {
        // An HMAC key is padded with zeros, so an empty password is a zero byte (SecretKeySpec refuses an empty key).
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256")) }
        val out = ByteArray(length)
        var at = 0
        var block = 1
        while (at < length) {
            mac.update(salt)
            for (shift in 24 downTo 0 step 8) mac.update((block ushr shift).toByte())
            val part = mac.doFinal()
            val size = minOf(part.size, length - at)
            part.copyInto(out, at, 0, size)
            at += size
            block++
        }
        return out
    }

    /** RFC 7914's scrypt with the costs above and p 1: the JDK has none, and this backend takes no library for the logins. */
    private fun scrypt(password: ByteArray, salt: ByteArray): ByteArray {
        val block = pbkdf2(password, salt, 4 * WORDS)
        var x = IntArray(WORDS) { i ->
            (block[4 * i].toInt() and 255) or ((block[4 * i + 1].toInt() and 255) shl 8) or
                ((block[4 * i + 2].toInt() and 255) shl 16) or (block[4 * i + 3].toInt() shl 24)
        }
        var y = IntArray(WORDS)
        val v = IntArray(N * WORDS)
        val t = IntArray(16)
        for (i in 0 until N) {
            x.copyInto(v, i * WORDS)
            blockMix(x, y, t)
            x = y.also { y = x }
        }
        repeat(N) {
            val j = (x[WORDS - 16] and (N - 1)) * WORDS
            for (k in 0 until WORDS) x[k] = x[k] xor v[j + k]
            blockMix(x, y, t)
            x = y.also { y = x }
        }
        for (i in 0 until WORDS) for (b in 0..3) block[4 * i + b] = (x[i] ushr (8 * b)).toByte()
        return pbkdf2(password, block, KEY_LENGTH)
    }

    /** scryptBlockMix: from and to hold 2r blocks of 16 words, the even ones of the output first. */
    private fun blockMix(from: IntArray, to: IntArray, t: IntArray) {
        from.copyInto(t, 0, WORDS - 16, WORDS)
        for (i in 0 until 2 * R) {
            for (k in 0..15) t[k] = t[k] xor from[16 * i + k]
            salsa8(t)
            t.copyInto(to, 16 * (i / 2) + if (i % 2 == 1) 16 * R else 0)
        }
    }

    /** The Salsa20/8 core. */
    private fun salsa8(b: IntArray) {
        var x0 = b[0]; var x1 = b[1]; var x2 = b[2]; var x3 = b[3]
        var x4 = b[4]; var x5 = b[5]; var x6 = b[6]; var x7 = b[7]
        var x8 = b[8]; var x9 = b[9]; var x10 = b[10]; var x11 = b[11]
        var x12 = b[12]; var x13 = b[13]; var x14 = b[14]; var x15 = b[15]
        repeat(4) {
            x4 = x4 xor (x0 + x12).rotateLeft(7); x8 = x8 xor (x4 + x0).rotateLeft(9)
            x12 = x12 xor (x8 + x4).rotateLeft(13); x0 = x0 xor (x12 + x8).rotateLeft(18)
            x9 = x9 xor (x5 + x1).rotateLeft(7); x13 = x13 xor (x9 + x5).rotateLeft(9)
            x1 = x1 xor (x13 + x9).rotateLeft(13); x5 = x5 xor (x1 + x13).rotateLeft(18)
            x14 = x14 xor (x10 + x6).rotateLeft(7); x2 = x2 xor (x14 + x10).rotateLeft(9)
            x6 = x6 xor (x2 + x14).rotateLeft(13); x10 = x10 xor (x6 + x2).rotateLeft(18)
            x3 = x3 xor (x15 + x11).rotateLeft(7); x7 = x7 xor (x3 + x15).rotateLeft(9)
            x11 = x11 xor (x7 + x3).rotateLeft(13); x15 = x15 xor (x11 + x7).rotateLeft(18)
            x1 = x1 xor (x0 + x3).rotateLeft(7); x2 = x2 xor (x1 + x0).rotateLeft(9)
            x3 = x3 xor (x2 + x1).rotateLeft(13); x0 = x0 xor (x3 + x2).rotateLeft(18)
            x6 = x6 xor (x5 + x4).rotateLeft(7); x7 = x7 xor (x6 + x5).rotateLeft(9)
            x4 = x4 xor (x7 + x6).rotateLeft(13); x5 = x5 xor (x4 + x7).rotateLeft(18)
            x11 = x11 xor (x10 + x9).rotateLeft(7); x8 = x8 xor (x11 + x10).rotateLeft(9)
            x9 = x9 xor (x8 + x11).rotateLeft(13); x10 = x10 xor (x9 + x8).rotateLeft(18)
            x12 = x12 xor (x15 + x14).rotateLeft(7); x13 = x13 xor (x12 + x15).rotateLeft(9)
            x14 = x14 xor (x13 + x12).rotateLeft(13); x15 = x15 xor (x14 + x13).rotateLeft(18)
        }
        b[0] += x0; b[1] += x1; b[2] += x2; b[3] += x3
        b[4] += x4; b[5] += x5; b[6] += x6; b[7] += x7
        b[8] += x8; b[9] += x9; b[10] += x10; b[11] += x11
        b[12] += x12; b[13] += x13; b[14] += x14; b[15] += x15
    }
}
