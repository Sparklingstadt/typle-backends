package typle

import com.sun.net.httpserver.HttpServer
import typle.auth.Github
import typle.auth.ProviderFetch
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A server on 127.0.0.1 that answers every request with handle (status, Content-Type or null, body) and counts them;
 * while broken it answers 500.
 */
class FakeServer(private val handle: (path: String, base: String) -> Triple<Int, String?, String>) {
    val broken = AtomicBoolean(false)
    val hits = AtomicInteger(0)
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            val (status, type, body) = if (broken.get()) Triple(500, null, "") else handle(exchange.requestURI.path, base)
            if (type != null) exchange.responseHeaders.set("Content-Type", type)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
    }

    fun stop() = server.stop(0)
}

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
    fun `the production timeouts`() {
        assertEquals(Duration.ofSeconds(10), ProviderFetch.TIMEOUT)
    }
}
