package typle

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.TestInstance
import typle.auth.UserRow
import typle.auth.reloginExpire
import typle.auth.reloginSetCookie
import typle.server.Backend
import typle.server.Database
import typle.server.DatabaseAuthStore
import typle.server.LoginSettings
import typle.server.Request
import typle.server.Sessions
import typle.server.execute
import typle.server.query
import typle.server.generateId
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val alphanumeric32 = Regex("^[A-Za-z0-9]{32}$")

/** server/internal/store/auth_test.go (the users and sessions) and TestGetSessionOfARealRow, against TYPLE_TEST_DATABASE_URL. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthStoreTest {
    private val url = System.getenv("TYPLE_TEST_DATABASE_URL")?.ifEmpty { null }
    private val db: Database? by lazy { url?.let(Database::open) }
    private val users = ArrayList<String>()

    private fun database(): Database {
        assumeTrue(url != null, "TYPLE_TEST_DATABASE_URL is not set")
        return db!!
    }

    private fun newId() = "kotlin-test:${Random.nextLong(1_000_000_000, 2_000_000_000)}".also { users += it }

    @AfterAll
    fun cleanUp() {
        val db = db ?: return
        db.withConnection { c -> c.execute("DELETE FROM typle_auth_users WHERE id = ANY(?)", c.createArrayOf("text", users.toTypedArray())) }
        db.source.close()
    }

    // A user and its sessions are made and read as Better Auth's internal adapter does: ids and tokens of 32 letters and
    // digits, a session found by its token whatever its end (the caller judges that), and signing out of every device
    // deleting every row of a user.
    @Test
    fun `TestUserAndSessionRows`() {
        val s = DatabaseAuthStore(database())
        val id = newId()
        val image = "https://example.test/a.png"
        val user = s.createUser(UserRow(id = id, name = "Alice", email = "$id@users.invalid", emailVerified = true, image = image,
            createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH))
        assertTrue(user.id == id && user.name == "Alice" && user.emailVerified && user.image == image, "$user")
        assertTrue(user.createdAt != Instant.EPOCH && user.createdAt == user.updatedAt && user.createdAt.nano % 1_000_000 == 0, "$user")
        val found = assertNotNull(s.findUser(id))
        assertEquals(user, found)
        assertNull(s.findUser(id + "x"))

        val expires = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MILLIS)
        val row = s.createSession(id, expires, "203.0.113.5", "Mozilla/5.0")
        assertTrue(alphanumeric32.matches(row.id) && alphanumeric32.matches(row.token) && row.id != row.token, "$row")
        assertTrue(row.userId == id && row.expiresAt == expires && row.createdAt == row.updatedAt, "$row")
        assertEquals("203.0.113.5" to "Mozilla/5.0", row.ipAddress to row.userAgent)

        val got = assertNotNull(s.findSession(row.token))
        assertEquals(row, got.session)
        assertEquals(user, got.user)
        assertNull(s.findSession(row.token + "x"))

        // An expired row is still found: getSession reads it, answers null and deletes it.
        val past = s.createSession(id, Instant.now().minus(Duration.ofHours(1)), "", "")
        assertNotNull(s.findSession(past.token))
        s.deleteSession(past.token)
        assertNull(s.findSession(past.token))
        s.deleteSession(past.token) // twice is nothing

        // Ended sessions of a user go, and only those: the live one and other users' stay.
        val live = s.createSession(id, Instant.now().plus(Duration.ofHours(1)), "", "")
        val ended = s.createSession(id, Instant.now().minus(Duration.ofHours(1)), "", "")
        s.deleteEndedSessions(id, Instant.now())
        assertNull(s.findSession(ended.token))
        assertNotNull(s.findSession(live.token))

        s.deleteUserSessions(id)
        assertNull(s.findSession(row.token))
        assertNull(s.findSession(live.token))
    }

    // A login's state is kept as a verification row (TestVerificationRows; its reading and deleting are the callback's):
    // an id of 32 letters and digits, the identifier and value as given, the end to the millisecond, made now.
    @Test
    fun `TestVerificationRows (creating one)`() {
        val db = database()
        val s = DatabaseAuthStore(db)
        val identifier = "auth-state:" + generateId(32)
        try {
            val later = Instant.now().plus(Duration.ofMinutes(1))
            val before = Instant.now().truncatedTo(ChronoUnit.MILLIS)
            s.createVerification(identifier, """{"old":true}""", later)
            Thread.sleep(5)
            s.createVerification(identifier, """{"new":true}""", later)
            val rows = db.withConnection { c ->
                c.query("SELECT id, value, expires_at, created_at, updated_at FROM typle_auth_verifications WHERE identifier = ? ORDER BY created_at", identifier) { r ->
                    buildList {
                        while (r.next()) add(listOf(r.getString(1), r.getString(2), r.getObject(3, java.time.OffsetDateTime::class.java).toInstant(),
                            r.getObject(4, java.time.OffsetDateTime::class.java).toInstant(), r.getObject(5, java.time.OffsetDateTime::class.java).toInstant()))
                    }
                }
            }
            assertEquals(listOf("""{"old":true}""", """{"new":true}"""), rows.map { it[1] })
            for (row in rows) {
                assertTrue(alphanumeric32.matches(row[0] as String), "$row")
                assertEquals(later.truncatedTo(ChronoUnit.MILLIS), row[2])
                assertTrue(row[3] == row[4] && !(row[3] as Instant).isBefore(before), "$row")
            }
            assertNotEquals(rows[0][0], rows[1][0])
        } finally {
            db.withConnection { it.execute("DELETE FROM typle_auth_verifications WHERE identifier = ?", identifier) }
        }
    }

    // TestVerificationRows (reading and deleting): the newest row is read, reading leaves it (a callback whose state
    // cookie does not check out must not burn the state), and an ended row is read once and then deleted.
    @Test
    fun `TestVerificationRows (reading and deleting)`() {
        val db = database()
        val s = DatabaseAuthStore(db)
        val identifier = "auth-state:" + generateId(32)
        try {
            val later = Instant.now().plus(Duration.ofMinutes(1))
            s.createVerification(identifier, """{"old":true}""", later)
            Thread.sleep(5)
            s.createVerification(identifier, """{"new":true}""", later)
            repeat(2) { assertEquals("""{"new":true}""", s.findVerification(identifier), "read $it") }
            s.deleteVerification(identifier)
            assertNull(s.findVerification(identifier))
            s.deleteVerification(identifier) // deleting again is nothing

            // An ended row is still read (the state's own expiresAt is judged by the caller), and then deleted.
            s.createVerification(identifier, """{"ended":true}""", Instant.now().minus(Duration.ofMinutes(1)))
            assertEquals("""{"ended":true}""", s.findVerification(identifier))
            assertNull(s.findVerification(identifier), "the ended row was kept")
        } finally {
            db.withConnection { it.execute("DELETE FROM typle_auth_verifications WHERE identifier = ?", identifier) }
        }
    }

    // An OAuth login's account row says which provider account belongs to which user, and keeps none of the provider's
    // tokens (NO_TOKENS of typle-r's databaseHooks); its user is made with it, in one transaction.
    @Test
    fun `TestAccountRows`() {
        val db = database()
        val s = DatabaseAuthStore(db)
        val id = newId()
        val sub = id.removePrefix("kotlin-test:")
        val provider = "kotlin-test"
        fun tokensAndScope() = db.withConnection { c ->
            c.query("""SELECT id, scope, num_nonnulls(access_token, refresh_token, id_token, access_token_expires_at, refresh_token_expires_at, password)
                FROM typle_auth_accounts WHERE provider_id = ? AND account_id = ?""", provider, sub) { r ->
                r.next()
                Triple(r.getString(1), r.getString(2), r.getInt(3))
            }
        }

        assertNull(s.findAccount(provider, sub))
        assertEquals(false, s.findUserByEmail("$id@users.invalid"))
        val image = "https://example.test/a.png"
        val user = s.createOAuthUser(UserRow(id, "Ann", "$id@users.invalid", true, image, Instant.EPOCH, Instant.EPOCH), provider, sub, "")
        assertTrue(user.id == id && user.name == "Ann" && user.createdAt != Instant.EPOCH, "$user")
        assertEquals(id, s.findAccount(provider, sub))
        assertEquals(true, s.findUserByEmail(id.uppercase() + "@USERS.INVALID"))
        val (accountId, scope, tokens) = tokensAndScope()
        assertTrue(alphanumeric32.matches(accountId) && scope == "" && tokens == 0, "$accountId $scope $tokens")

        // A second account of the same provider account is refused; one of another provider for the same user is not.
        assertTrue(runCatching { s.createAccount(id, provider, sub, "") }.isFailure, "a second row of one provider account was made")
        s.createAccount(id, "$provider-2", sub, "openid,email")
        // A user whose account cannot be made is not made either.
        val other = id + "x"
        users += other
        assertTrue(runCatching { s.createOAuthUser(UserRow(other, "B", "$other@users.invalid", true, null, Instant.EPOCH, Instant.EPOCH), provider, sub, "") }.isFailure)
        assertNull(s.findUser(other), "the user of a refused account was kept")

        // A sign-in updates the account row, still without tokens.
        db.withConnection {
            it.execute("UPDATE typle_auth_accounts SET access_token = 'x', updated_at = now() - interval '1 hour' WHERE provider_id = ? AND account_id = ?", provider, sub)
        }
        s.updateAccountOnSignIn(provider, sub)
        val fresh = db.withConnection { c ->
            c.query("""SELECT access_token IS NULL AND updated_at > now() - interval '1 minute' FROM typle_auth_accounts
                WHERE provider_id = ? AND account_id = ?""", provider, sub) { r -> r.next() && r.getBoolean(1) }
        }
        assertTrue(fresh, "account after sign-in")

        // The profile follows the provider: a new name and image; a blank name and no image leave them; the address never
        // changes.
        Thread.sleep(2)
        s.updateUserProfile(id, "Bob", null)
        var got = assertNotNull(s.findUser(id))
        assertTrue(got.name == "Bob" && got.image == image && got.email == "$id@users.invalid" && got.updatedAt.isAfter(user.updatedAt), "$got")
        s.updateUserProfile(id, "  ", "https://example.test/b.png")
        got = assertNotNull(s.findUser(id))
        assertTrue(got.name == "Bob" && got.image == "https://example.test/b.png", "$got")
    }

    @Test
    fun `TestGenerateID`() {
        val seen = HashSet<String>()
        repeat(50) {
            val id = generateId(32)
            assertTrue(alphanumeric32.matches(id) && seen.add(id), id)
        }
        assertEquals(32, generateId(0).length)
        assertEquals(10, generateId(10).length)
    }

    // The real tables answer as the fake rows do: a session is read and cached, then signed out.
    @Test
    fun `TestGetSessionOfARealRow`() {
        val db = database()
        val s = DatabaseAuthStore(db)
        val id = newId()
        s.createUser(UserRow(id, "Real", "$id@users.invalid", true, null, Instant.EPOCH, Instant.EPOCH))
        val row = s.createSession(id, Instant.now().plus(Duration.ofDays(1)), "", "")
        val settings = LoginSettings.read(mapOf("AUTH_URL" to testBase, "BETTER_AUTH_SECRET" to testSecret))
        val backend = Backend(true, { db }, { settings })
        fun request(method: String, path: String) = backend.handle(Request(method, "/api/auth/$path",
            listOf("Origin" to testBase, "Cookie" to "$tokenCookie=${Sessions.sign(row.token, testSecret)}")) { ByteArray(0) })
        val response = request("GET", "get-session")
        val answer = answerOf(response)
        assertEquals(id to row.token, answer.at("user", "id") to answer.at("session", "token"))
        assertEquals(1, setCookies(response, dataCookie).size)
        assertEquals(200, request("POST", "sign-out").status)
        assertEquals("null", request("GET", "get-session").text())
        assertNull(s.findSession(row.token))
    }
}

/** server/internal/auth/relogin_test.go. */
class ReloginTest {
    @Test
    fun `TestReloginCookies`() {
        assertEquals("typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax", reloginSetCookie(false))
        assertEquals("typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", reloginExpire(false))
        assertEquals("typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; Secure; SameSite=Lax", reloginSetCookie(true))
        assertEquals("typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax", reloginExpire(true))
        assertNotEquals(reloginSetCookie(true), reloginSetCookie(false))
    }
}
