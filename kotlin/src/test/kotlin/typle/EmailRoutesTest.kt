package typle

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import typle.auth.EmailLimits
import typle.auth.UserRow
import typle.auth.isEmailAccount
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.JsonWriter
import typle.lib.jsObject
import typle.mail.Mail
import typle.mail.Mailer
import typle.server.Backend
import typle.server.Database
import typle.server.DatabaseAuthStore
import typle.server.LoginSettings
import typle.server.Request
import typle.server.Response
import typle.server.Sessions
import typle.server.execute
import typle.server.query
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The email login and the weekly report on a real database, with a fake Resend (server/internal/web/email_test.go).

private const val FIRST = "first password 1!"
private const val SECOND = "second password 2!"
private const val STATUS_TRUE = """{"status":true}"""
private const val SIGNED_IN = """{"status":"signedIn"}"""
private const val REPORT = "/api/account/weekly-report"
private const val SEND = "/api/weekly-report/send"
private const val FRESH = "/api/auth/get-session?disableCookieCache=1"

class EmailRoutesTest {
    private val url = System.getenv("TYPLE_TEST_DATABASE_URL")?.ifEmpty { null }
    private val tag = "kotlin" + UUID.randomUUID().toString().replace("-", "").take(16)
    private val db: Database by lazy {
        assumeTrue(url != null, "TYPLE_TEST_DATABASE_URL is not set")
        Database.open(url!!)
    }
    private var now: Instant = Instant.now().truncatedTo(ChronoUnit.MILLIS)
    private val mails = ArrayList<JsObject>()

    /** What the fake Resend answers. */
    private var status = 200
    private val resend = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") {
            val sent = JsonParser.parse(it.requestBody.readAllBytes().decodeToString()) as JsObject
            if (status == 200) mails += sent
            it.sendResponseHeaders(status, -1)
            it.close()
        }
        start()
    }
    private val backend by lazy {
        Backend(true, { db }, { LoginSettings.read(mapOf("AUTH_URL" to testBase, "BETTER_AUTH_SECRET" to testSecret, "CRON_SECRET" to "cron")) }, now = { now },
            mailer = Mailer("key", "Typle <a@example.test>", "http://127.0.0.1:${resend.address.port}", tag), background = { it() })
    }

    @AfterEach
    fun cleanUp() {
        resend.stop(0)
        if (url == null) return
        db.withConnection { c ->
            for (table in listOf("typle_workspaces", "typle_records")) {
                c.execute("DELETE FROM $table WHERE owner_id IN (SELECT id FROM typle_auth_users WHERE strpos(email, ?) > 0)", tag)
            }
            c.execute("DELETE FROM typle_auth_users WHERE strpos(email, ?) > 0", tag)
            c.execute("DELETE FROM typle_auth_limits WHERE strpos(key, ?) > 0", tag)
        }
        db.source.close()
    }

    /** A browser keeps the cookies it is given. Each has an address of its own. */
    private inner class Browser(private val name: String) {
        val jar = LinkedHashMap<String, String>()

        fun send(method: String, path: String, body: JsObject? = null, headers: Map<String, String?> = emptyMap()): Response {
            val all = LinkedHashMap<String, String?>()
            all["Origin"] = testBase
            all["X-Forwarded-For"] = "$name-$tag"
            if (body != null) all["Content-Type"] = "application/json"
            if (jar.isNotEmpty()) all["Cookie"] = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
            all += headers
            val sent = all.entries.mapNotNull { (key, value) -> value?.let { key to it } }
            val response = backend.handle(Request(method, path.substringBefore('?'), sent, path.substringAfter('?', "")) {
                (body?.let(JsonWriter::stringify) ?: "").toByteArray()
            })
            for (set in allSetCookies(response)) {
                if ("Max-Age=0" in set) jar.remove(set.substringBefore('=')) else jar[set.substringBefore('=')] = cookieValueOf(set)
            }
            return response
        }

        fun post(path: String, vararg fields: Pair<String, Any?>) = send("POST", "/api/auth$path", jsObject(*fields))

        fun signIn(email: String, password: String) = post("/sign-in/email", "email" to email, "password" to password)
    }

    private fun address(name: String) = "$name.$tag@example.test"

    private fun expect(status: Int, body: String, response: Response) = assertEquals(status to body, response.status to response.text().trimEnd('\n'))

    private fun expectCode(status: Int, code: String, response: Response) =
        assertEquals(status to code, response.status to (JsonParser.parse(response.text()) as JsObject)["code"], response.text())

    /** The link of the latest mail, of which there are to be count. */
    private fun link(count: Int): String {
        assertEquals(count, mails.size)
        return Regex("http\\S+").find(mails.last()["text"] as String)!!.value
    }

    private fun token(count: Int) = link(count).substringAfter("#token=")

    private fun <T> one(sql: String, vararg arguments: Any?, read: (java.sql.ResultSet) -> T): T =
        db.withConnection { c -> c.query(sql, *arguments) { assertTrue(it.next(), sql); read(it) } }

    /** The browser name signed in to a new, confirmed account of address(name). */
    private fun signedUp(name: String): Browser {
        val (b, sent) = Browser(name) to mails.size
        expect(200, STATUS_TRUE, b.post("/sign-up/email", "email" to address(name), "password" to FIRST))
        expect(200, SIGNED_IN, b.post("/confirm-email", "token" to token(sent + 1)))
        return b
    }

    @Test
    fun `without mail there is neither the login nor the report`() {
        val off = Backend(true, { null }, { LoginSettings.read(mapOf("AUTH_URL" to testBase, "BETTER_AUTH_SECRET" to testSecret)) })
        for ((method, path) in listOf("POST" to "/api/auth/sign-in/email", "POST" to "/api/auth/confirm-email", "POST" to "/api/unsubscribe", "GET" to REPORT)) {
            expect(404, """{"error":"notFound"}""", off.handle(Request(method, path, listOf("Content-Type" to "application/json")) { "{}".toByteArray() }))
        }
    }

    @Test
    fun `signing up, confirming and signing in`() {
        val (a, b) = Browser("a") to Browser("b")
        val typed = " " + address("a").uppercase()
        expectCode(400, "INVALID_PASSWORD", a.post("/sign-up/email", "email" to typed, "password" to "password 1234"))
        expect(200, STATUS_TRUE, a.post("/sign-up/email", "email" to typed, "password" to FIRST, "callbackURL" to "/edit", "id" to "x", "name" to "Eve"))
        assertTrue(link(1).startsWith("$testBase/verified?returnTo=%2Fedit#token="), link(1))
        val token = token(1)
        val id = one("SELECT id FROM typle_auth_users WHERE email = ? AND NOT email_verified AND name = ?", address("a"), "a.$tag") { it.getString(1) }
        assertTrue(isEmailAccount(id), id)
        expectCode(403, "EMAIL_NOT_VERIFIED", a.signIn(address("a"), FIRST))

        // Whoever has the link but neither the browser nor the password gets no further.
        expect(200, """{"status":"password"}""", b.post("/confirm-email", "token" to token))
        expectCode(401, "INVALID_EMAIL_OR_PASSWORD", b.post("/confirm-email", "token" to token, "password" to SECOND))
        expect(200, SIGNED_IN, a.post("/confirm-email", "token" to token))
        expect(200, """{"status":"confirmed"}""", b.post("/confirm-email", "token" to token, "password" to FIRST))
        assertEquals(setOf(tokenCookie, dataCookie), a.jar.keys.toSet()) // The signup cookie is gone.

        val response = b.post("/sign-in/email", "email" to address("a"), "password" to FIRST, "rememberMe" to false)
        assertTrue(response.status == 200 && "\"user\":{\"name\":\"a." in response.text(), response.text())
        val ends = one("SELECT min(expires_at) FROM typle_auth_sessions WHERE user_id = ?", id) { it.getObject(1, java.time.OffsetDateTime::class.java).toInstant() }
        assertEquals(now.plus(Duration.ofHours(24)), ends)
        assertNotNull(b.jar[dontCookie])
    }

    @Test
    fun `signing up does not tell whether an address is taken`() {
        signedUp("a")
        val b = Browser("b")
        val (taken, free) = listOf("a", "free").map { name ->
            val response = b.post("/sign-up/email", "email" to address(name), "password" to SECOND)
            Triple(response.status, response.text(), allSetCookies(response).map { it.replaceFirst(Regex("=[^;]+"), "=") })
        }
        assertEquals(taken, free)
        assertEquals(Mail.registered("ja", "").subject, mails[1]["subject"])
        expectCode(401, "INVALID_EMAIL_OR_PASSWORD", Browser("c").signIn(address("a"), FIRST + "x"))
    }

    @Test
    fun `a sign-up replaces an account nobody confirmed`() {
        val (attacker, owner) = Browser("x") to Browser("o")
        expect(200, STATUS_TRUE, attacker.post("/sign-up/email", "email" to address("a"), "password" to FIRST))
        val old = token(1)
        expect(200, STATUS_TRUE, owner.post("/sign-up/email", "email" to address("a"), "password" to SECOND))
        expectCode(400, "INVALID_TOKEN", attacker.post("/confirm-email", "token" to old))
        expect(200, """{"status":"password"}""", attacker.post("/confirm-email", "token" to token(2)))
        expect(200, SIGNED_IN, owner.post("/confirm-email", "token" to token(2)))
    }

    @Test
    fun `failed logins and mails are limited`() {
        signedUp("a")
        val b = Browser("b")
        repeat(5) { expectCode(401, "INVALID_EMAIL_OR_PASSWORD", b.signIn(address("a"), SECOND)) }
        expectCode(401, "INVALID_EMAIL_OR_PASSWORD", b.signIn(address("a"), FIRST))
        now = now.plus(Duration.ofMinutes(15))
        assertEquals(200, b.signIn(address("a"), FIRST).status)
        assertEquals(0, one("SELECT count(*) FROM typle_auth_limits WHERE key = ?", EmailLimits.loginFailEmail(address("a")).key) { it.getInt(1) })

        for (name in listOf("c", "d", "e", "f")) expect(200, STATUS_TRUE, Browser(name).post("/request-password-reset", "email" to address("m")))
        assertEquals(3, one("SELECT count FROM typle_auth_limits WHERE key = ?", EmailLimits.mailTarget(address("m")).key) { it.getInt(1) })
        val many = Browser("many")
        repeat(5) { expect(200, STATUS_TRUE, many.post("/sign-up/email", "email" to address("p$it"), "password" to FIRST)) }
        expect(429, """{"message":"Too many requests"}""", many.post("/sign-up/email", "email" to address("p5"), "password" to FIRST))
    }

    @Test
    fun `setting a new password with a mailed link`() {
        val (a, b) = signedUp("a") to Browser("b")
        expect(200, STATUS_TRUE, b.post("/request-password-reset", "email" to address("a")))
        assertTrue(link(2).startsWith("$testBase/reset-password#token="), link(2))
        val token = token(2)
        expectCode(400, "WEAK_PASSWORD", b.post("/reset-password", "token" to token, "newPassword" to "short"))
        expect(200, STATUS_TRUE, b.post("/reset-password", "token" to token, "newPassword" to SECOND))
        expectCode(400, "INVALID_TOKEN", b.post("/reset-password", "token" to token, "newPassword" to FIRST))
        expect(200, "null", a.send("GET", FRESH))
        expectCode(401, "INVALID_EMAIL_OR_PASSWORD", b.signIn(address("a"), FIRST))

        expect(200, STATUS_TRUE, b.post("/request-password-reset", "email" to address("a")))
        now = now.plus(Duration.ofMinutes(31))
        expectCode(400, "INVALID_TOKEN", b.post("/reset-password", "token" to token(3), "newPassword" to FIRST))
    }

    @Test
    fun `changing the password ends the other sessions`() {
        val (a, b) = signedUp("a") to Browser("b")
        assertEquals(200, b.signIn(address("a"), FIRST).status)
        expectCode(401, "UNAUTHORIZED", Browser("c").post("/change-password", "currentPassword" to FIRST, "newPassword" to SECOND))
        expectCode(400, "INVALID_PASSWORD", a.post("/change-password", "currentPassword" to SECOND, "newPassword" to SECOND))
        expect(200, STATUS_TRUE, a.post("/change-password", "currentPassword" to FIRST, "newPassword" to SECOND, "revokeOtherSessions" to false))
        assertTrue(address("a") in a.send("GET", FRESH).text())
        expect(200, "null", b.send("GET", FRESH))

        // An account of another login has no password.
        val id = "github:${Random.nextLong(1_000_000_000, 2_000_000_000)}"
        val rows = DatabaseAuthStore(db)
        rows.createUser(UserRow(id = id, name = "G", email = "$id.$tag@users.invalid", emailVerified = true, image = null, createdAt = now, updatedAt = now))
        val github = Browser("g")
        github.jar[tokenCookie] = Sessions.sign(rows.createSession(id, now.plus(Duration.ofDays(1)), "", "").token, testSecret)
        expectCode(400, "CREDENTIAL_ACCOUNT_NOT_FOUND", github.post("/change-password", "currentPassword" to FIRST, "newPassword" to SECOND))
        expect(403, """{"error":"forbiddenRequest"}""", github.send("GET", REPORT))
    }

    // The dates are far ahead: the workspace's routes hold the session to the real clock.
    @Test
    fun `the weekly report's setting, run and stop link`() {
        now = Instant.parse("2098-12-24T03:00:00Z")
        val a = signedUp("a")
        fun run(want: String) = expect(200, want, Browser("cron").send("GET", SEND, headers = mapOf("Authorization" to "Bearer cron")))
        // The rows of other tests and runs are not this one's.
        db.withConnection { it.execute("DELETE FROM typle_weekly_reports") }
        expect(200, """{"enabled":true}""", a.send("GET", REPORT))
        expect(400, """{"error":"invalidWorkspace"}""", a.send("PUT", REPORT, jsObject("timeZone" to "Mars/Base")))
        expect(200, """{"enabled":true}""", a.send("PUT", REPORT, jsObject("timeZone" to "Asia/Tokyo")))
        expect(401, """{"error":"loginRequired"}""", Browser("cron").send("GET", SEND))
        run("""{"sent":0,"empty":0,"failed":0,"left":false}""")

        val id = one("SELECT id FROM typle_auth_users WHERE email = ?", address("a")) { it.getString(1) }
        val stop = one("SELECT stop_token::text FROM typle_weekly_reports WHERE owner_id = ?", id) { it.getString(1) }
        fun body(text: String) = JsonParser.parse(text) as JsObject
        val list = """{"id":"one","name":"One","createdAt":"2026-01-01","words":[{"display":"a","input":"a","annotation":""}],"records":[]}"""
        assertEquals(200, a.send("PUT", "/api/workspace", body("""{"accountId":"$id","revision":0,"lists":[$list]}""")).status)
        val record = """{"id":"r1","time":61,"date":"2098-12-23T03:00:00.000Z","mistakes":0,"accuracy":90}"""
        assertEquals(201, a.send("POST", "/api/workspace/records", body("""{"accountId":"$id","listId":"one","record":$record}""")).status)

        // The next Monday in Japan, first with Resend refusing the mail: the week stays due.
        now = Instant.parse("2098-12-28T22:00:00Z")
        status = 429
        run("""{"sent":0,"empty":0,"failed":1,"left":true}""")
        status = 200
        run("""{"sent":1,"empty":0,"failed":0,"left":false}""")
        run("""{"sent":0,"empty":0,"failed":0,"left":false}""")
        assertTrue("One: 1回" in mails.last()["text"] as String, "${mails.last()["text"]}")
        assertEquals("<$testBase/api/unsubscribe?token=$stop>", mails.last().at("headers", "List-Unsubscribe"))
        now = Instant.parse("2099-01-04T22:00:00Z")
        run("""{"sent":0,"empty":1,"failed":0,"left":false}""")

        // The mail's own link stops it, with neither a session nor the app's Origin; a look at it does not.
        val stranger = Browser("s")
        val looked = stranger.send("GET", "/api/unsubscribe?token=$stop")
        assertEquals(303 to "/unsubscribe#token=$stop", looked.status to looked.header("Location"))
        assertNull(looked.header("Content-Type"))
        expect(200, """{"enabled":true}""", a.send("GET", REPORT))
        assertEquals(200, stranger.send("POST", "/api/unsubscribe?token=$stop", headers = mapOf("Origin" to null)).status)
        expect(200, """{"enabled":false}""", a.send("PUT", REPORT, jsObject("timeZone" to "UTC")))
        assertEquals(400, stranger.send("POST", "/api/unsubscribe?token=broken").status)
    }
}
