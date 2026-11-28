package typle.server

import typle.lib.DemoWorkspace
import typle.lib.WorkspaceChange
import typle.lib.jsObject
import java.security.MessageDigest
import java.time.Instant

// src/server/demoReset.ts: putting the shared demo account back to its sample, every day at 4:00 in Japan (vercel.json's
// cron calls GET /api/demo/reset at 19:00 UTC).

/** The workspaces ResetDemo reads and writes as a save does (readWorkspace and writeWorkspace of src/server/workspace.ts). */
interface WorkspaceStore {
    fun read(owner: String): SavedWorkspace?

    /** Throws Conflict when the workspace is no longer at revision. */
    fun write(owner: String, revision: Long, change: WorkspaceChange): SavedWorkspace
}

class DatabaseWorkspaceStore(private val db: Database) : WorkspaceStore {
    override fun read(owner: String): SavedWorkspace? = db.withConnection { Workspace.readSavedWorkspace(it, owner) }
    override fun write(owner: String, revision: Long, change: WorkspaceChange): SavedWorkspace = Workspace.writeWorkspace(db, owner, revision, change)
}

object DemoReset {
    /** How many times a reset is tried when a visitor's save comes between its read and its write. */
    const val ATTEMPTS = 3

    /**
     * resetDemoWorkspace: writes the demo sample over the demo account's workspace as a save would, so that its records
     * become the sample's, and the revision goes up, never back to 1, so that a screen still open on the old data gets a
     * conflict and reads it again. The live sessions are left alone (a visitor stays signed in and sees the sample on the
     * next read); ended ones are deleted, as Better Auth deletes one only when it is read again and the demo's are many
     * and short. Returns the revision it saved.
     */
    fun reset(sessions: AuthStore, workspaces: WorkspaceStore, now: Instant): Int {
        val owner = Account.DEMO_ACCOUNT_ID
        sessions.deleteEndedSessions(owner, now)
        val sample = DemoWorkspace.at(now)
        var attempt = 1
        while (true) {
            val saved = workspaces.read(owner)
            try {
                return workspaces.write(owner, (saved?.revision ?: 0).toLong(), sample).revision
            } catch (error: Conflict) {
                if (attempt >= ATTEMPTS) throw error
            }
            attempt++
        }
    }

    /** cronAuthorized: whether authorization is `Bearer <secret>`, compared in constant time. A blank secret matches nothing. */
    fun cronAuthorized(authorization: String?, secret: String): Boolean {
        if (secret.isEmpty() || authorization.isNullOrEmpty()) return false
        return MessageDigest.isEqual(authorization.toByteArray(Charsets.UTF_8), "Bearer $secret".toByteArray(Charsets.UTF_8))
    }

    /**
     * GET /api/demo/reset (answerDemoReset), which Vercel Cron calls with `Authorization: Bearer <CRON_SECRET>`: 401
     * without that secret, 404 while the demo login is off, else the reset and the revision it saved. Both come from the
     * environment, not from the login settings, as typle-r reads them.
     */
    fun answer(
        request: Request, cronSecret: String, demoLogin: Boolean, sessions: () -> AuthStore?, workspaces: () -> WorkspaceStore?, now: Instant,
        report: (Request, Throwable, String) -> Unit,
    ): Response {
        if (!cronAuthorized(request.header("Authorization"), cronSecret)) return Answers.refuse(401, "loginRequired")
        if (!demoLogin) return Answers.refuse(404, "notFound")
        return try {
            val revision = reset(
                sessions() ?: throw IllegalStateException("no database to reset the demo in"),
                workspaces() ?: throw IllegalStateException("no database to reset the demo in"), now,
            )
            Answers.reply(200, jsObject("revision" to revision))
        } catch (error: Exception) {
            report(request, error, "demo.reset")
            Answers.refuse(503, "databaseUnavailable")
        }
    }
}
