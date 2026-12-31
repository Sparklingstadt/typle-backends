package typle.server

import typle.auth.SessionRow
import typle.auth.UserRow
import typle.lib.jsTrim
import java.security.SecureRandom
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicReference

// server/internal/store/auth.go: the rows Better Auth's internal adapter (better-auth/dist/db/internal-adapter.mjs) reads
// and writes for the login, users, sessions and OAuth states (typle_auth_users, typle_auth_sessions, typle_auth_verifications). A user's id is the account ID
// (github:<n>), the owner_id of its data. The account rows (typle_auth_accounts) say which provider account
// (provider_id, account_id: GitHub's numeric id; the Sparklingstadt ID rows made before typle-r v2.72.0 are left as they
// are) belongs to which user; typle-r keeps none of the provider's tokens on them (NO_TOKENS of databaseHooks.account in
// src/server/betterAuth.ts), so the token columns are always NULL.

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

    /**
     * findVerificationValue, as the OAuth callback reads its state's row (parseGenericState): the value of the newest row
     * of identifier, whatever its end (the state's own expiresAt is judged by the caller); null when there is none.
     */
    fun findVerification(identifier: String): String?

    /** findVerification for a row that must not have ended at now, as a password reset reads its link's; null when it has. */
    fun findVerificationUntil(identifier: String, now: Instant): String?

    /** deleteVerificationByIdentifier: every row of identifier goes, which the callback does once the state cookie checks out. */
    fun deleteVerification(identifier: String)

    /** The user of the account row of a provider account (findAccountOwnerByKey); null when there is no row. */
    fun findAccount(providerId: String, accountId: String): String?

    /**
     * createAccount: a row with an id of 32 letters and digits, made now, with the scope the token answer granted (its
     * scopes joined by commas, "" for none) and no token.
     */
    fun createAccount(userId: String, providerId: String, accountId: String, scope: String)

    /**
     * The sign-up of handleOAuthUserInfo (better-auth/dist/oauth2/link-account.mjs): the user (as createUser makes it) and
     * its account row (as createAccount), in one transaction (runWithTransaction), so that neither is kept without the other.
     */
    fun createOAuthUser(user: UserRow, providerId: String, accountId: String, scope: String): UserRow

    /**
     * The updateAccount of a sign-in to an account that has its row: the fresh tokens it would write are cleared by
     * typle-r's hook (NO_TOKENS), so only updated_at changes (and a token left by anything else is cleared).
     */
    fun updateAccountOnSignIn(providerId: String, accountId: String)

    /** Whether a user has this address, compared in lower case (findUserByEmail). */
    fun findUserByEmail(email: String): Boolean

    /**
     * The updateUser of a sign-in that copies the provider's name and image onto the user (overrideUserInfoOnSignIn),
     * through typle-r's user-update hook: the address (and whether it is confirmed) never changes, a blank name leaves the
     * name as it is, and a null image (none given) leaves the image. updated_at is now.
     */
    fun updateUserProfile(userId: String, name: String, image: String?)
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
internal fun dateNow(): Instant = Instant.now().truncatedTo(ChronoUnit.MILLIS)

internal fun Instant.toSql(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

private fun ResultSet.instant(column: Int): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

/** The rows in the app's database (typle-r's tables, migration 0042). */
class DatabaseAuthStore(private val db: Database) : AuthStore {
    internal companion object {
        const val SESSION_COLUMNS = "s.id, s.token, s.user_id, s.expires_at, s.created_at, s.updated_at, s.ip_address, s.user_agent"
        const val USER_COLUMNS = "u.id, u.name, u.email, u.email_verified, u.image, u.created_at, u.updated_at"

        fun session(rows: ResultSet) = SessionRow(
            id = rows.getString(1), token = rows.getString(2), userId = rows.getString(3), expiresAt = rows.instant(4),
            createdAt = rows.instant(5), updatedAt = rows.instant(6), ipAddress = rows.getString(7), userAgent = rows.getString(8),
        )

        /** The user's columns starting at column from. */
        /**
         * VERIFICATION_CLEANUP_INTERVAL_MS: how often a read of a verification deletes every row that has ended. The
         * next time is the process's, as the internal adapter's is its instance's.
         */
        val CLEANUP_INTERVAL: java.time.Duration = java.time.Duration.ofMinutes(1)
        val nextCleanup = AtomicReference(Instant.EPOCH)

        /** createSession on c, which may be in a transaction. */
        fun insertSession(c: Connection, userId: String, expiresAt: Instant, ip: String, userAgent: String): SessionRow {
            val created = dateNow()
            val row = SessionRow(id = generateId(32), token = generateId(32), userId = userId, expiresAt = expiresAt.truncatedTo(ChronoUnit.MILLIS),
                createdAt = created, updatedAt = created, ipAddress = ip, userAgent = userAgent)
            c.execute("""INSERT INTO typle_auth_sessions (id, token, user_id, expires_at, created_at, updated_at, ip_address, user_agent)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", row.id, row.token, userId, row.expiresAt.toSql(), created.toSql(), created.toSql(), ip, userAgent)
            return row
        }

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

    override fun createSession(userId: String, expiresAt: Instant, ip: String, userAgent: String): SessionRow =
        db.withConnection { insertSession(it, userId, expiresAt, ip, userAgent) }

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

    override fun findVerification(identifier: String): String? = verification(identifier)?.first

    override fun findVerificationUntil(identifier: String, now: Instant): String? = verification(identifier)?.takeIf { !it.second.isBefore(now) }?.first

    /** The value and the end of the newest row of identifier. */
    private fun verification(identifier: String): Pair<String, Instant>? = db.withConnection { c ->
        val found = c.query("""SELECT value, expires_at FROM typle_auth_verifications WHERE identifier = ? ORDER BY created_at DESC LIMIT 1""",
            identifier) { rows -> if (rows.next()) rows.getString(1) to rows.instant(2) else null }
        // As findVerificationValue does after its read: at most once a minute every ended row goes, and otherwise the
        // ended rows of identifier when the row found has ended.
        val now = Instant.now()
        val due = nextCleanup.get()
        val clean = !now.isBefore(due) && nextCleanup.compareAndSet(due, now.plus(CLEANUP_INTERVAL))
        when {
            clean -> c.execute("DELETE FROM typle_auth_verifications WHERE expires_at < ?", now.toSql())
            found != null && found.second.isBefore(now) ->
                c.execute("DELETE FROM typle_auth_verifications WHERE identifier = ? AND expires_at < ?", identifier, now.toSql())
        }
        found
    }

    override fun deleteVerification(identifier: String) =
        db.withConnection { it.execute("DELETE FROM typle_auth_verifications WHERE identifier = ?", identifier) }

    override fun findAccount(providerId: String, accountId: String): String? = db.withConnection { c ->
        c.query("SELECT user_id FROM typle_auth_accounts WHERE provider_id = ? AND account_id = ?", providerId, accountId) { rows ->
            if (rows.next()) rows.getString(1) else null
        }
    }

    private fun insertAccount(c: Connection, userId: String, providerId: String, accountId: String, scope: String) {
        val created = dateNow().toSql()
        c.execute("""INSERT INTO typle_auth_accounts (id, account_id, provider_id, user_id, scope, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)""", generateId(32), accountId, providerId, userId, scope, created, created)
    }

    override fun createAccount(userId: String, providerId: String, accountId: String, scope: String) =
        db.withConnection { insertAccount(it, userId, providerId, accountId, scope) }

    override fun createOAuthUser(user: UserRow, providerId: String, accountId: String, scope: String): UserRow {
        val created = dateNow()
        db.transaction { c ->
            c.execute("""INSERT INTO typle_auth_users (id, name, email, email_verified, image, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", user.id, user.name, user.email, user.emailVerified, user.image, created.toSql(), created.toSql())
            insertAccount(c, user.id, providerId, accountId, scope)
        }
        return user.copy(createdAt = created, updatedAt = created)
    }

    override fun updateAccountOnSignIn(providerId: String, accountId: String) = db.withConnection {
        it.execute("""UPDATE typle_auth_accounts SET access_token = NULL, refresh_token = NULL, id_token = NULL,
            access_token_expires_at = NULL, refresh_token_expires_at = NULL, updated_at = ? WHERE provider_id = ? AND account_id = ?""",
            dateNow().toSql(), providerId, accountId)
    }

    override fun findUserByEmail(email: String): Boolean = db.withConnection { c ->
        c.query("SELECT 1 FROM typle_auth_users WHERE email = ?", email.lowercase()) { it.next() }
    }

    override fun updateUserProfile(userId: String, name: String, image: String?) = db.withConnection {
        val newName = if (name.jsTrim().isNotEmpty()) name else null
        it.execute("""UPDATE typle_auth_users SET name = COALESCE(?, name), image = CASE WHEN ? THEN ? ELSE image END, updated_at = ?
            WHERE id = ?""", newName, image != null, image, dateNow().toSql(), userId)
    }
}
