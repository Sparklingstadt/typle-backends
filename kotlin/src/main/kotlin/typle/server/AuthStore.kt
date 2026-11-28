package typle.server

import typle.auth.SessionRow
import typle.auth.UserRow
import java.security.SecureRandom
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

// server/internal/store/auth.go: the rows Better Auth's internal adapter (better-auth/dist/db/internal-adapter.mjs) reads
// and writes for the login, users, sessions and OAuth states (typle_auth_users, typle_auth_sessions, typle_auth_verifications). A user's id is the account ID
// (github:<n>, sid:<sub>), the owner_id of its data.

/** A session row and its user's, as findSession of the internal adapter gives them. */
data class SessionAndUser(val session: SessionRow, val user: UserRow)

/** The rows of Better Auth's internal adapter that /api/auth reads, writes and deletes (DatabaseAuthStore; fakes in the tests). */
interface AuthStore {
    /** findSession: the session row of token and its user's, whatever the session's end (getSession judges that); null for none. */
    fun findSession(token: String): SessionAndUser?

    /** deleteSession: the row of token goes, and nothing happens when there is none. */
    fun deleteSession(token: String)

    /** deleteSessions of a user: signing out of every device. */
    fun deleteUserSessions(userId: String)

    /**
     * The sessions of userId that ended before now (resetDemoWorkspace in src/server/demoReset.ts: Better Auth deletes an
     * ended session only when it is read again).
     */
    fun deleteEndedSessions(userId: String, now: Instant)

    /**
     * createSession: a row for userId ending at expiresAt, with an id and a token of 32 letters and digits each
     * (generateId), made now, and the caller's address and user agent as they are (Better Auth writes "" for those it
     * does not know).
     */
    fun createSession(userId: String, expiresAt: Instant, ip: String, userAgent: String): SessionRow

    /** The user with this id; null when there is none. */
    fun findUser(id: String): UserRow?

    /** createUser: the row user, made now (its createdAt and updatedAt are not read), as it is stored. */
    fun createUser(user: UserRow): UserRow

    /**
     * createVerificationValue: a row of identifier and value ending at expiresAt, with an id of 32 letters and digits
     * (generateId), made now. A login start keeps its OAuth state so (generateGenericState).
     */
    fun createVerification(identifier: String, value: String, expiresAt: Instant)
}

private const val ID_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
private val random = SecureRandom()

/**
 * generateId of @better-auth/core/utils/id: size letters and digits (32 when size is not positive), as
 * createRandomStringGenerator("a-z", "A-Z", "0-9") writes them.
 */
fun generateId(size: Int = 32): String {
    val n = if (size <= 0) 32 else size
    return String(CharArray(n) { ID_ALPHABET[random.nextInt(ID_ALPHABET.length)] })
}

/** A date as JavaScript's new Date() has it: to the millisecond, so that it reads back as it was cached. */
private fun dateNow(): Instant = Instant.now().truncatedTo(ChronoUnit.MILLIS)

private fun Instant.toSql(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

private fun ResultSet.instant(column: Int): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

/** The rows in the app's database (typle-r's tables, migration 0042). */
class DatabaseAuthStore(private val db: Database) : AuthStore {
    private companion object {
        const val SESSION_COLUMNS = "s.id, s.token, s.user_id, s.expires_at, s.created_at, s.updated_at, s.ip_address, s.user_agent"
        const val USER_COLUMNS = "u.id, u.name, u.email, u.email_verified, u.image, u.created_at, u.updated_at"

        fun session(rows: ResultSet) = SessionRow(
            id = rows.getString(1), token = rows.getString(2), userId = rows.getString(3), expiresAt = rows.instant(4),
            createdAt = rows.instant(5), updatedAt = rows.instant(6), ipAddress = rows.getString(7), userAgent = rows.getString(8),
        )

        /** The user's columns starting at column from. */
        fun user(rows: ResultSet, from: Int) = UserRow(
            id = rows.getString(from), name = rows.getString(from + 1), email = rows.getString(from + 2),
            emailVerified = rows.getBoolean(from + 3), image = rows.getString(from + 4), createdAt = rows.instant(from + 5),
            updatedAt = rows.instant(from + 6),
        )
    }

    override fun findSession(token: String): SessionAndUser? = db.withConnection { c ->
        c.query("SELECT $SESSION_COLUMNS, $USER_COLUMNS FROM typle_auth_sessions s JOIN typle_auth_users u ON u.id = s.user_id WHERE s.token = ?", token) { rows ->
            if (rows.next()) SessionAndUser(session(rows), user(rows, 9)) else null
        }
    }

    override fun deleteSession(token: String) = db.withConnection { it.execute("DELETE FROM typle_auth_sessions WHERE token = ?", token) }

    override fun deleteUserSessions(userId: String) = db.withConnection { it.execute("DELETE FROM typle_auth_sessions WHERE user_id = ?", userId) }

    override fun deleteEndedSessions(userId: String, now: Instant) = db.withConnection {
        it.execute("DELETE FROM typle_auth_sessions WHERE user_id = ? AND expires_at < ?", userId, now.toSql())
    }

    override fun createSession(userId: String, expiresAt: Instant, ip: String, userAgent: String): SessionRow {
        val created = dateNow()
        val row = SessionRow(id = generateId(32), token = generateId(32), userId = userId, expiresAt = expiresAt.truncatedTo(ChronoUnit.MILLIS),
            createdAt = created, updatedAt = created, ipAddress = ip, userAgent = userAgent)
        db.withConnection {
            it.execute("""INSERT INTO typle_auth_sessions (id, token, user_id, expires_at, created_at, updated_at, ip_address, user_agent)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", row.id, row.token, userId, row.expiresAt.toSql(), created.toSql(), created.toSql(), ip, userAgent)
        }
        return row
    }

    override fun findUser(id: String): UserRow? = db.withConnection { c ->
        c.query("SELECT $USER_COLUMNS FROM typle_auth_users u WHERE u.id = ?", id) { rows -> if (rows.next()) user(rows, 1) else null }
    }

    override fun createUser(user: UserRow): UserRow {
        val created = dateNow()
        db.withConnection {
            it.execute("""INSERT INTO typle_auth_users (id, name, email, email_verified, image, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", user.id, user.name, user.email, user.emailVerified, user.image, created.toSql(), created.toSql())
        }
        return user.copy(createdAt = created, updatedAt = created)
    }

    override fun createVerification(identifier: String, value: String, expiresAt: Instant) {
        val created = dateNow()
        db.withConnection {
            it.execute("""INSERT INTO typle_auth_verifications (id, identifier, value, expires_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)""", generateId(32), identifier, value, expiresAt.truncatedTo(ChronoUnit.MILLIS).toSql(), created.toSql(), created.toSql())
        }
    }
}
