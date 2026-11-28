package typle

import typle.auth.Github
import typle.auth.ProviderFetch
import typle.auth.RemoteKeys
import typle.auth.SidDiscovery
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// Review Focus 7: every request to a provider gives up at its timeout. The functions take the timeout, so the tests
// pass a short one and a server that sleeps; the production values are asserted as constants.
class ProviderTimeoutTest {
    private val servers = ArrayList<FakeServer>()
    private val client = ProviderFetch.defaultClient

    // Answers only once the test is over (the latch), so it never answers within a timeout and teardown does not wait.
    private val over = CountDownLatch(1)

    private fun sleeping() = FakeServer { _, _ -> over.await(5, TimeUnit.SECONDS); Triple(200, "application/json", "{}") }.also { servers += it }

    @AfterTest
    fun stop() {
        over.countDown()
        servers.forEach { it.stop() }
    }

    private fun assertGivesUp(what: String, call: () -> Unit) {
        val started = System.nanoTime()
        assertFailsWith<Exception>(what) { call() }
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofMillis(1500), "$what waited past its timeout")
    }

    @Test
    fun `the token exchange gives up after its timeout`() {
        val server = sleeping()
        assertGivesUp("postForm") { ProviderFetch.postForm(client, server.base + "/token", "a=b", timeout = Duration.ofMillis(300)) }
    }

    @Test
    fun `GitHub user gives up after its timeout`() {
        val server = sleeping()
        assertGivesUp("fetchUser") { Github.fetchUser(client, server.base + "/user", "token", Duration.ofMillis(300)) }
    }

    @Test
    fun `the key set fetch gives up after its timeout`() {
        val server = sleeping()
        assertGivesUp("RemoteKeys.fetch") { RemoteKeys.fetch(client, server.base + "/jwks", Duration.ofMillis(300)) }
    }

    @Test
    fun `the production timeouts`() {
        assertEquals(Duration.ofSeconds(5), RemoteKeys.TIMEOUT)
        assertEquals(Duration.ofSeconds(10), ProviderFetch.TIMEOUT)
        assertEquals(Duration.ofSeconds(10), SidDiscovery.TIMEOUT)
    }
}
