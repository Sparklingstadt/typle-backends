package typle

import typle.auth.DEMO_SESSION
import typle.auth.DEMO_USER
import typle.auth.LOCAL_SESSION
import typle.auth.LOCAL_USER
import typle.auth.Limiter
import typle.auth.LoginUser
import typle.auth.accountEmail
import typle.auth.clientIp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// server/internal/auth/ratelimit_test.go and local_test.go.

class RateLimitTest {
    private class Clock(var now: Instant = Instant.parse("2026-11-28T12:00:00Z")) {
        fun at() = now
    }

    @Test
    fun limiterRules() {
        val c = Clock()
        val l = Limiter(c::at)
        // /sign-in/demo: 20 a minute per address.
        for (i in 1..20) assertTrue(l.allow("/sign-in/demo", "1.1.1.1").allowed, "demo request $i refused")
        val refused = l.allow("/sign-in/demo", "1.1.1.1")
        assertFalse(refused.allowed)
        assertEquals(60, refused.retryAfter)
        // Another address and another path count apart.
        assertTrue(l.allow("/sign-in/demo", "2.2.2.2").allowed)
        assertTrue(l.allow("/get-session", "1.1.1.1").allowed)
        // A refused request does not extend the window: 59 s later the retry is 1 s, and after 61 s it is allowed.
        c.now = c.now.plusSeconds(59)
        val later = l.allow("/sign-in/demo", "1.1.1.1")
        assertFalse(later.allowed)
        assertEquals(1, later.retryAfter)
        c.now = c.now.plusSeconds(2)
        assertTrue(l.allow("/sign-in/demo", "1.1.1.1").allowed)
    }

    @Test
    fun limiterDefaultsAndSpecialRules() {
        val c = Clock()
        val l = Limiter(c::at)
        fun count(path: String, n: Int) = (0 until n).count { l.allow(path, "9.9.9.9").allowed }
        assertEquals(1000, count("/get-session", 1010))
        assertEquals(3, count("/sign-in/local", 10))
        assertEquals(100, count("/sign-in/social", 150))
        assertEquals(100, count("/sign-out", 150))
        // The default window is 10 s.
        c.now = c.now.plusSeconds(10)
        assertTrue(l.allow("/sign-out", "9.9.9.9").allowed)
        // Paths of the 60 s rule that Better Auth has, though no route answers them.
        assertEquals(3, count("/email-otp/request-password-reset", 5))
        // The prefix rules: sign-up, change-password and change-email count 3 in 10 s too.
        assertEquals(3, count("/sign-up/other", 5))
        assertEquals(3, count("/change-password/x", 5))
        assertEquals(3, count("/change-email", 5))
        assertEquals(3, count("/forget-password/x", 5))
        // The email login's.
        for (path in listOf("/sign-up/email", "/sign-in/email", "/confirm-email", "/change-password")) assertEquals(30, count(path, 40), path)
    }

    // Without an address the path has one shared bucket.
    @Test
    fun limiterSharesABucketWithoutAnAddress() {
        val l = Limiter(Clock()::at)
        repeat(3) { l.allow("/sign-in/local", "") }
        assertFalse(l.allow("/sign-in/local", "").allowed, "the shared bucket was not shared")
        assertTrue(l.allow("/sign-in/local", "3.3.3.3").allowed, "an address was counted with the shared bucket")
    }

    @Test
    fun limiterIsSafeToShareBetweenThreads() {
        val l = Limiter(Clock()::at)
        val allowed = AtomicInteger()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val jobs = (0 until 8).map {
            pool.submit {
                start.await()
                repeat(50) { if (l.allow("/sign-out", "5.5.5.5").allowed) allowed.incrementAndGet() }
            }
        }
        start.countDown()
        jobs.forEach { it.get() }
        pool.shutdown()
        assertEquals(100, allowed.get())
    }

    @Test
    fun clientIp() {
        val cases = linkedMapOf(
            "203.0.113.9" to "203.0.113.9",
            " 203.0.113.9 " to "203.0.113.9",
            "::ffff:203.0.113.9" to "203.0.113.9",
            "::FFFF:203.0.113.9" to "203.0.113.9",
            "0:0:0:0:0:ffff:203.0.113.9" to "203.0.113.9",
            "::ffff:cb00:7109" to "203.0.113.9",
            "2001:DB8::1" to "2001:0db8:0000:0000:0000:0000:0000:0000",
            "2001:db8:1:2:3:4:5:6" to "2001:0db8:0001:0002:0000:0000:0000:0000",
            "::1" to "0000:0000:0000:0000:0000:0000:0000:0000",
            "::" to "0000:0000:0000:0000:0000:0000:0000:0000",
            "1:2:3:4:5:6:7::" to "0001:0002:0003:0004:0000:0000:0000:0000",
            "::1.2.3.4" to "0000:0000:0000:0000:0000:0000:0000:0000",
            "" to "",
            "," to "",
            "not an address" to "",
            "203.0.113.9, 10.0.0.1" to "", // More than one: no trusted proxies, so none is trusted.
            "10.0.0.1," to "10.0.0.1",
            "203.0.113.256" to "",
            "203.0.113.09" to "",
            "203.0.113" to "",
            "fe80::1%eth0" to "",
            "::ffff:1.2.3" to "",
            "1:2:3:4:5:6:7:8:9" to "",
            "1::2::3" to "",
            ":::" to "",
            "12345::1" to "",
            "[::1]" to "",
        )
        for ((header, want) in cases) assertEquals(want, clientIp(header), "clientIp($header)")
        assertEquals("", clientIp(null))
    }

    @Test
    fun accountsOfTheMadeUpLogins() {
        assertEquals(LoginUser("github:0", "ローカル練習用", ""), LOCAL_USER)
        assertEquals(LoginUser("demo:shared", "デモアカウント", ""), DEMO_USER)
        assertEquals("github:0@users.invalid", accountEmail("github:0"))
        assertEquals(30L * 24, LOCAL_SESSION.toHours())
        assertEquals(48L, DEMO_SESSION.toHours())
        assertEquals(Duration.ofDays(2), DEMO_SESSION)
    }
}
