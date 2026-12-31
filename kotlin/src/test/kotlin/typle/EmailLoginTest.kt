package typle

import com.sun.net.httpserver.HttpServer
import typle.auth.ConfirmToken
import typle.auth.EmailLimits
import typle.auth.Password
import typle.auth.limitIp
import typle.auth.newEmailAccountId
import typle.auth.passwordProblem
import typle.auth.realEmail
import typle.auth.returnPath
import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.Undefined
import typle.lib.WeekTotals
import typle.lib.WeeklyReport
import typle.lib.WorkspaceDocuments
import typle.mail.Locales
import typle.mail.Mail
import typle.mail.MailRefused
import typle.mail.Mailer
import typle.mail.ReportLinks
import typle.mail.WeeklyMail
import java.io.IOException
import java.net.InetSocketAddress
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The functions of the email login and the weekly report against what typle-r's own answer, as the Go backend's tests of
// server/internal/{auth,password,mail,workspace} hold them.

private fun JsObject.text(name: String) = this[name] as String

private fun JsObject.pairs(name: String, value: String, count: String) =
    objects(this[name]).map { it.text(value) to (it[count] as Double).toInt() }

private fun totals(fields: JsObject) =
    WeekTotals((fields["count"] as Double).toInt(), fields["seconds"] as Double, (fields["days"] as Double).toInt(), fields["accuracy"] as Double?)

/** A report of the fixtures as WeeklyReport has it. */
private fun report(fields: JsObject): WeeklyReport = WeeklyReport(
    totals(fields), LocalDate.parse(fields.text("week")), (fields["previous"] as? JsObject)?.let(::totals), (fields["daySeconds"] as JsArray).map { it as Double },
    fields.pairs("lists", "name", "count"), fields.pairs("words", "text", "count"),
)

private fun shown(t: WeekTotals?) = t?.run { listOf(count, seconds, days, accuracy) }
private fun shown(r: WeeklyReport?) = r?.run { listOf(shown(this as WeekTotals), week, shown(previous), daySeconds, lists, words) }

class EmailLoginTest {
    private val fixture = Fixtures.generated("email-login")

    private fun each(name: String, answer: (String?) -> Any?) {
        val items = objects(fixture[name])
        assertTrue(items.isNotEmpty())
        for (item in items) assertEquals(item["output"], answer(item["input"] as String?), "$name(${item["input"]})")
    }

    @Test
    fun `addresses, passwords, return paths, client addresses and languages match typle-r`() {
        each("realEmail") { realEmail(it!!) }
        each("passwordProblem") { passwordProblem(it!!) }
        each("returnPath") { returnPath(it!!) }
        each("clientIp") { limitIp(it) }
        each("mailLocale") { Locales.of(it) }
        each("timeZones") { WeeklyReport.timeZone(it!!) != null }
    }

    @Test
    fun `hashes match Better Auth's`() {
        for (item in objects(fixture["passwords"])) {
            assertTrue(Password.verify(item.text("hash"), item.text("password")), item.text("password"))
            assertFalse(Password.verify(item.text("hash"), item.text("password") + "x"))
        }
        val made = Password.hash("ｐａｓｓ")
        assertTrue(Regex("[0-9a-f]{32}:[0-9a-f]{128}").matches(made), made)
        assertTrue(Password.verify(made, "pass"))
        assertFailsWith<Password.InvalidHash> { Password.verify("broken", "pass") }
    }

    @Test
    fun `the token of a confirmation link matches Better Auth's`() {
        val want = fixture["token"] as JsObject
        val issued = Instant.ofEpochSecond((want["issuedAt"] as Double).toLong())
        val (secret, token) = want.text("secret") to want.text("token")
        val claims = ConfirmToken.Claims(want.text("email"), want.text("userId"))
        assertEquals(token, ConfirmToken.make(secret, claims.email, claims.userId, issued))
        assertEquals(claims, ConfirmToken.read(token, secret, issued.plusSeconds(24 * 60 * 60 - 1)))
        assertNull(ConfirmToken.read(token, secret, issued.plusSeconds(24 * 60 * 60)))
        assertNull(ConfirmToken.read(token, "another", issued))
        assertNull(ConfirmToken.read("broken", secret, issued))
    }

    @Test
    fun `account IDs and the day's limit`() {
        val id = newEmailAccountId()
        assertTrue(Regex("email:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}").matches(id), id)
        assertNotEquals(id, newEmailAccountId())
        val now = Instant.parse("2027-01-01T00:59:00Z")
        assertEquals(Triple("mail:global:2027-01-01", 80, 0), EmailLimits.mailDaily("", now).run { Triple(key, max, reserve) })
        assertEquals("mail:global:e2e:2027-01-01" to 30, EmailLimits.weeklyDaily("e2e", now).run { key to reserve })
    }

    private fun assertMail(want: JsObject, got: Mail, message: String) {
        assertEquals(want["subject"] to want["text"], got.subject to got.text, message)
        if ("html" in want) assertEquals(want["html"], got.html, message)
        if ("headers" in want) assertEquals((want["headers"] as JsObject).entries.associate { it.key to it.value }, got.headers as Map<*, *>, message)
    }

    @Test
    fun `the mails of the login match typle-r's`() {
        val mails = fixture["mails"] as JsObject
        val link = mails.text("link")
        for (locale in Locales.all) {
            val want = mails[locale] as JsObject
            assertMail(want["verify"] as JsObject, Mail.verify(locale, link), locale)
            assertMail(want["reset"] as JsObject, Mail.reset(locale, link), locale)
            assertMail(want["registered"] as JsObject, Mail.registered(locale, link), locale)
        }
    }

    @Test
    fun `the weekly report and its mails match typle-r's`() {
        for (item in objects(fixture["lastEndedWeek"])) {
            assertEquals(item.text("week"), WeeklyReport.lastEndedWeek(Instant.parse(item.text("now")), assertNotNull(WeeklyReport.timeZone(item.text("timeZone")))).toString())
        }
        val weekly = Fixtures.generated("weekly-report")
        val lists = WorkspaceDocuments.decode(weekly["lists"], null, JsArray(), Undefined).library.lists
        for (item in objects(weekly["reports"])) {
            val got = WeeklyReport.of(lists, LocalDate.parse(item.text("week")), WeeklyReport.timeZone(item.text("timeZone"))!!)
            assertEquals(shown((item["report"] as? JsObject)?.let(::report)), shown(got), "${item["week"]} in ${item["timeZone"]}")
        }
        val links = (weekly["links"] as JsObject).run { ReportLinks(text("home"), text("stop"), text("oneClick")) }
        for (item in objects(weekly["mails"])) for (locale in Locales.all) {
            val fields = item["report"] as JsObject
            assertMail((item["mails"] as JsObject)[locale] as JsObject, WeeklyMail.of(report(fields), locale, links), "${fields["week"]} $locale")
        }
    }

    @Test
    fun `a mail Resend refuses is told from one that may have gone`() {
        var status = 200
        var sent = "" to ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") {
            sent = it.requestBody.readAllBytes().decodeToString() to it.requestHeaders.getFirst("Authorization")
            it.sendResponseHeaders(status, -1)
            it.close()
        }
        server.start()
        val mailer = Mailer("key", "Typle <a@example.test>", "http://127.0.0.1:${server.address.port}")
        try {
            mailer.send("b@example.test", Mail("S", "a & b"))
            assertEquals("""{"from":"Typle <a@example.test>","to":["b@example.test"],"subject":"S","text":"a & b"}""" to "Bearer key", sent)
            status = 429
            assertEquals(429, assertFailsWith<MailRefused> { mailer.send("b@example.test", Mail("S", "")) }.status)
        } finally {
            server.stop(0)
        }
        assertFailsWith<IOException> { mailer.send("b@example.test", Mail("S", "")) }
    }
}
