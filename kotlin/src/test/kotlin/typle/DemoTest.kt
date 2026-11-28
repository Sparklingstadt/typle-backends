package typle

import org.junit.jupiter.api.Assumptions.assumeTrue
import typle.auth.SessionRow
import typle.auth.UserRow
import typle.lib.Catalog
import typle.lib.DemoWorkspace
import typle.lib.Interests
import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.WorkspaceChange
import typle.lib.WorkspaceRequest
import typle.lib.isoDate
import typle.server.AuthStore
import typle.server.Backend
import typle.server.Conflict
import typle.server.Database
import typle.server.DatabaseAuthStore
import typle.server.DatabaseWorkspaceStore
import typle.server.LoginSettings
import typle.server.Request
import typle.server.Response
import typle.server.SavedWorkspace
import typle.server.SessionAndUser
import typle.server.WorkspaceStore
import typle.server.execute
import typle.server.query
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

// server/internal/workspace/demo_test.go and server/internal/web/demo_reset_test.go: the demo sample and
// GET /api/demo/reset.

class DemoWorkspaceTest {
    /** The fixture of the Go tests, made from typle-r's demoWorkspace by scripts/make-demo-fixture.cjs, read in place. */
    private val fixture = JsonParser.parse(File(Fixtures.repository, "server/internal/workspace/testdata/demo-workspace.json").readText()) as JsObject

    @Test
    fun `TestDemoWorkspaceMatchesTypleR`() {
        val now = Instant.parse(fixture["now"] as String)
        val demo = DemoWorkspace.at(now)
        assertJsonEquals(fixture["lists"], demo.lists, "lists")
        assertJsonEquals(fixture["packs"], demo.packs, "packs")
        assertJsonEquals(fixture["devices"], demo.devices, "devices")
        assertJsonEquals(fixture["interests"], demo.interests, "interests")
    }

    // The week starts on Monday 0:00 in Japan, whatever day it is in UTC.
    @Test
    fun `TestDemoWeekStart`() {
        for ((now, want) in mapOf(
            "2026-11-25T03:00:00Z" to "2026-11-22T15:00:00.000Z", // Wednesday noon in Japan
            "2026-11-22T14:59:59Z" to "2026-11-15T15:00:00.000Z", // Sunday 23:59:59 in Japan
            "2026-11-22T15:00:00Z" to "2026-11-22T15:00:00.000Z", // Monday 0:00 in Japan
            "2026-11-23T04:00:00Z" to "2026-11-22T15:00:00.000Z", // the cron's time, Monday 13:00 in Japan
        )) {
            assertEquals(want, isoDate(DemoWorkspace.weekStart(Instant.parse(now)).toDouble()), "weekStart($now)")
        }
    }

    // Every list and pack the demo makes is one a save of it accepts.
    @Test
    fun `TestDemoWorkspaceIsSaveable`() {
        val demo = DemoWorkspace.at(Instant.parse("2026-11-28T04:00:00Z"))
        assertTrue(demo.packs!!.size == 4 && demo.lists!!.size >= 4, "${demo.packs!!.size} packs, ${demo.lists!!.size} lists")
        Interests.decodeInterests(demo.interests)
        WorkspaceRequest.validateLists(JsArray(demo.lists!!))
        // As a save writes it: the packs follow the catalog.
        assertTrue(Catalog.official.isNotEmpty())
    }
}

private const val CRON = "Bearer cron-secret"

/** A store of workspaces and ended sessions that DemoReset reads and writes, with the failures the tests ask for. */
private class FakeWorkspaces : RowStore(), WorkspaceStore {
    var saved: SavedWorkspace? = null
    var failure: Exception? = null
    var conflicts = 0
    var writes = ArrayList<Pair<Long, WorkspaceChange>>()
    val endedDeleted = ArrayList<Pair<String, Instant>>()

    override fun deleteEndedSessions(userId: String, now: Instant) { endedDeleted += userId to now }

    override fun read(owner: String): SavedWorkspace? {
        failure?.let { throw it }
        return saved
    }

    override fun write(owner: String, revision: Long, change: WorkspaceChange): SavedWorkspace {
        if (conflicts > 0) { conflicts--; throw Conflict() }
        writes += revision to change
        val next = SavedWorkspace(JsArray(), null, JsArray(), null, revision.toInt() + 1)
        saved = next
        return next
    }
}

private fun resetBackend(fake: FakeWorkspaces?, env: Map<String, String>, reports: MutableList<String> = ArrayList()) =
    Backend(true, { null }, { LoginSettings.read(mapOf("AUTH_URL" to testBase, "BETTER_AUTH_SECRET" to testSecret) + env) }, { fake }, { authNow },
        { _, _, operation -> reports += operation }, null, { fake },
        cronSecret = { env["CRON_SECRET"] ?: "" }, demoLogin = { env["DEMO_LOGIN"] == "1" })

private fun reset(backend: Backend, authorization: String?, method: String = "GET"): Response =
    backend.handle(Request(method, "/api/demo/reset", listOfNotNull(authorization?.let { "Authorization" to it })) { ByteArray(0) })

private val resetOn = mapOf("CRON_SECRET" to "cron-secret", "DEMO_LOGIN" to "1")

class DemoResetTest {
    private fun expectError(response: Response, status: Int, key: String) = assertEquals(status to "{\"error\":\"$key\"}\n", response.status to response.text())

    @Test
    fun `TestDemoResetRefusals`() {
        val h = resetBackend(FakeWorkspaces(), resetOn)
        for (authorization in listOf(null, "Bearer wrong", "cron-secret", "Bearer cron-secre", "Bearer cron-secret2")) {
            expectError(reset(h, authorization), 401, "loginRequired")
        }
        // A blank secret matches nothing, not even a blank Bearer.
        val blank = resetBackend(FakeWorkspaces(), mapOf("DEMO_LOGIN" to "1"))
        for (authorization in listOf(null, "Bearer ", "Bearer")) expectError(reset(blank, authorization), 401, "loginRequired")
        // Without DEMO_LOGIN the right secret finds nothing.
        expectError(reset(resetBackend(FakeWorkspaces(), mapOf("CRON_SECRET" to "cron-secret")), CRON), 404, "notFound")
        // Only GET.
        for (method in listOf("POST", "HEAD", "PUT", "PATCH", "DELETE", "OPTIONS")) {
            val response = reset(h, CRON, method)
            expectError(response, 405, "methodNotAllowed")
            assertEquals("GET", response.header("Allow"))
        }
    }

    // typle-r reads CRON_SECRET and DEMO_LOGIN from the environment: the reset does not need valid login settings.
    @Test
    fun `the reset does not depend on AUTH_URL`() {
        val fake = FakeWorkspaces()
        val backend = Backend(true, { null }, { null }, { fake }, { authNow }, { _, _, _ -> }, null, { fake },
            cronSecret = { "cron-secret" }, demoLogin = { true })
        assertEquals(200, reset(backend, CRON).status)
    }

    @Test
    fun `TestDemoResetWhenTheDatabaseFails`() {
        val fails = FakeWorkspaces().apply { failure = IllegalStateException("timeout") }
        val reports = ArrayList<String>()
        expectError(reset(resetBackend(fails, resetOn, reports), CRON), 503, "databaseUnavailable")
        assertEquals(listOf("demo.reset"), reports)
        // Without a database at all.
        val none = ArrayList<String>()
        expectError(reset(resetBackend(null, resetOn, none), CRON), 503, "databaseUnavailable")
        assertEquals(listOf("demo.reset"), none)
    }

    // A visitor's save that comes between the read and the write is a conflict, tried again up to 3 times.
    @Test
    fun `TestDemoResetTriesAgainOnAConflict`() {
        for ((conflicts, want) in mapOf(0 to 200, 2 to 200, 3 to 503)) {
            val racing = FakeWorkspaces().apply { this.conflicts = conflicts; saved = SavedWorkspace(JsArray(), null, JsArray(), null, 4) }
            val response = reset(resetBackend(racing, resetOn), CRON)
            assertEquals(want, response.status, "$conflicts conflicts: ${response.text()}")
        }
    }

    // The reset writes over the revision it read, deletes the ended sessions of the demo account at the clock's now.
    @Test
    fun `the reset writes the sample over the revision it read`() {
        val fake = FakeWorkspaces().apply { saved = SavedWorkspace(JsArray(), null, JsArray(), null, 4) }
        val response = reset(resetBackend(fake, resetOn), CRON)
        assertEquals(200 to "{\"revision\":5}\n", response.status to response.text())
        assertEquals("private, no-store", response.header("Cache-Control"))
        assertEquals(listOf("demo:shared" to authNow), fake.endedDeleted)
        assertEquals(listOf(4L), fake.writes.map { it.first })
        assertJsonEquals(DemoWorkspace.at(authNow).lists, fake.writes[0].second.lists)
    }
}

/** TestDemoReset of the Go backend against the real tables (TYPLE_TEST_DATABASE_URL). */
class DemoResetDatabaseTest {
    private val url = System.getenv("TYPLE_TEST_DATABASE_URL")?.ifEmpty { null }

    @Test
    fun `TestDemoReset`() {
        assumeTrue(url != null, "TYPLE_TEST_DATABASE_URL is not set")
        val db = Database.open(url!!)
        val sessions = DatabaseAuthStore(db)
        val workspaces = DatabaseWorkspaceStore(db)
        val owner = "demo:shared"
        val existed = db.withConnection { c -> c.query("SELECT 1 FROM typle_auth_users WHERE id = ?", owner) { it.next() } }
        val hadWorkspace = db.withConnection { c -> c.query("SELECT 1 FROM typle_workspaces WHERE owner_id = ?", owner) { it.next() } }
        val tokens = ArrayList<String>()
        try {
            // The shared demo account's user, whose sessions and workspace the reset touches: the row the demo login makes
            // (its name and made-up address), so that a later E2E demo login in the same database finds what it would have made.
            db.withConnection { c ->
                c.execute("INSERT INTO typle_auth_users (id, name, email, email_verified, image) VALUES (?, ?, ?, true, '') ON CONFLICT (id) DO NOTHING",
                    owner, "デモアカウント", "demo:shared@users.invalid")
            }
            val live = sessions.createSession(owner, Instant.now().plus(Duration.ofHours(1)), "", "").also { tokens += it.token }
            val ended = sessions.createSession(owner, Instant.now().minus(Duration.ofHours(1)), "", "").also { tokens += it.token }
            val before = workspaces.read(owner)?.revision ?: 0

            val backend = Backend(true, { db }, { LoginSettings.read(mapOf("AUTH_URL" to testBase, "BETTER_AUTH_SECRET" to testSecret, "DEMO_LOGIN" to "1", "CRON_SECRET" to "cron-secret")) })
            val response = reset(backend, CRON)
            assertEquals(200 to "{\"revision\":${before + 1}}\n", response.status to response.text())
            assertEquals("private, no-store", response.header("Cache-Control"))
            assertNull(sessions.findSession(ended.token), "the ended demo session is still there")
            assertNotNull(sessions.findSession(live.token), "the live demo session was deleted")
            assertEquals(before + 1, workspaces.read(owner)?.revision)
            // Reset again: the revision goes up, never back.
            assertEquals("{\"revision\":${before + 2}}\n", reset(backend, CRON).text())
            // What was saved is the sample (its lists, records and followed packs).
            val saved = workspaces.read(owner)!!
            assertEquals(listOf("demo-git", "demo-words"), saved.lists.take(2).map { (it as JsObject)["id"] })
            assertEquals(5, ((saved.lists[1] as JsObject)["records"] as JsArray).size)
        } finally {
            db.withConnection { c ->
                c.execute("DELETE FROM typle_auth_sessions WHERE token = ANY(?)", c.createArrayOf("text", tokens.toTypedArray()))
                if (!hadWorkspace) {
                    c.execute("DELETE FROM typle_records WHERE owner_id = ?", owner)
                    c.execute("DELETE FROM typle_workspaces WHERE owner_id = ?", owner)
                }
                if (!existed) c.execute("DELETE FROM typle_auth_users WHERE id = ?", owner)
            }
            db.source.close()
        }
    }
}
