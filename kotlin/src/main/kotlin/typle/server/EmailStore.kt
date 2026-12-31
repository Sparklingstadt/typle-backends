package typle.server

import typle.auth.EMAIL_ACCOUNT_PREFIX
import typle.auth.Limit
import typle.auth.SessionRow
import typle.auth.UserRow
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate

// server/internal/store/email.go and reports.go: the rows of the email login, its limits (typle_auth_limits,
// src/server/limits.ts) and its users with their password, which is on the account row of the provider "credential" whose
// account_id is the user's id; and who gets the weekly report mail (typle_weekly_reports).

/** A user of an address with the password's hash, null when the account has none. */
data class EmailUser(val user: UserRow, val hash: String?)

/** An account that may be due a report: its address, and the row that says how to write it. */
data class DueReport(val owner: String, val email: String, val locale: String, val timeZone: String, val stopToken: String, val lastWeek: LocalDate)

/** A sign-up whose user row could not be made, such as when another made the same address first. */
class UserNotCreated(cause: Exception) : Exception("the user could not be created", cause)

class EmailStore(private val db: Database) {
    private companion object {
        const val CREDENTIAL = "credential"
        private val named = Regex("(?<!:):([a-z]+)")

        /** The statement of countHit, with the values of its names in order. */
        const val COUNT_HIT = """INSERT INTO typle_auth_limits AS l (key, count, window_start, blocked_until)
            VALUES (:key, 1, :now::timestamptz, CASE WHEN 1 >= :max::int THEN :now::timestamptz + make_interval(secs => :window::int) END)
            ON CONFLICT (key) DO UPDATE SET
              count = CASE WHEN l.window_start + make_interval(secs => :window::int) <= :now::timestamptz THEN 1 ELSE l.count + 1 END,
              window_start = CASE WHEN l.window_start + make_interval(secs => :window::int) <= :now::timestamptz THEN :now::timestamptz ELSE l.window_start END,
              blocked_until = CASE
                WHEN (CASE WHEN l.window_start + make_interval(secs => :window::int) <= :now::timestamptz THEN 1 ELSE l.count + 1 END) >= :max::int
                THEN :now::timestamptz + make_interval(secs => :window::int) END
            WHERE (l.blocked_until IS NULL OR l.blocked_until <= :now::timestamptz)
              AND (l.count < :open::int OR l.window_start + make_interval(secs => :window::int) <= :now::timestamptz)"""
    }

    private fun Connection.update(sql: String, vararg params: Any?): Int = statement(sql, *params).use { it.executeUpdate() }

    /**
     * countHit: counts one hit of limit at now in a single upsert, and says whether the hit was recorded. A key that is
     * blocked, or has only the limit's reserve left, is left as it is.
     */
    fun countHit(limit: Limit, now: Instant): Boolean {
        val values = mapOf("key" to limit.key, "now" to now.toSql(), "max" to limit.max, "window" to limit.window.seconds.toInt(), "open" to limit.max - limit.reserve)
        val params: List<Any?> = named.findAll(COUNT_HIT).map { values.getValue(it.groupValues[1]) }.toList()
        return db.withConnection { it.update(named.replace(COUNT_HIT, "?"), *params.toTypedArray()) } > 0
    }

    /** undoHit: takes back one hit of an attempt that turned out not to count. It never lifts a block. */
    fun undoHit(key: String, now: Instant) = db.withConnection {
        it.execute("""UPDATE typle_auth_limits SET count = GREATEST(count - 1, 0)
            WHERE key = ? AND (blocked_until IS NULL OR blocked_until <= ?)""", key, now.toSql())
    }

    /** clearHits: forgets the hits of key. */
    fun clearHits(key: String) = db.withConnection { it.execute("DELETE FROM typle_auth_limits WHERE key = ?", key) }

    /** pruneLimits: deletes the rows whose window and block both ended over a day before now. */
    fun pruneLimits(now: Instant) = db.withConnection {
        it.execute("""DELETE FROM typle_auth_limits WHERE window_start < ?::timestamptz - interval '2 days'
            AND (blocked_until IS NULL OR blocked_until < ?::timestamptz - interval '1 day')""", now.toSql(), now.toSql())
    }

    /** findUserByEmail with the user's password; null for an address of no user. */
    fun user(email: String): EmailUser? = db.withConnection { c ->
        c.query("""SELECT ${DatabaseAuthStore.USER_COLUMNS}, a.password FROM typle_auth_users u
            LEFT JOIN typle_auth_accounts a ON a.user_id = u.id AND a.provider_id = '$CREDENTIAL' AND a.account_id = u.id WHERE u.email = ?""", email) { rows ->
            if (rows.next()) EmailUser(DatabaseAuthStore.user(rows, 1), rows.getString(8)) else null
        }
    }

    /** The password of the user's account row (findCredentialAccount); null when it has none. */
    fun passwordHash(userId: String): String? = db.withConnection { c ->
        c.query("SELECT password FROM typle_auth_accounts WHERE user_id = ? AND provider_id = '$CREDENTIAL' AND account_id = ?", userId, userId) { rows ->
            if (rows.next()) rows.getString(1) else null
        }
    }

    /**
     * Deletes the account of this login whose address email was never confirmed: a new sign-up replaces it, and with it its
     * password and the link sent for it.
     */
    fun deleteUnconfirmed(email: String) = db.withConnection {
        it.execute("DELETE FROM typle_auth_users WHERE email = ? AND NOT email_verified AND starts_with(id, '$EMAIL_ACCOUNT_PREFIX')", email)
    }

    private fun insertCredential(c: Connection, userId: String, hash: String) {
        val created = dateNow().toSql()
        c.execute("""INSERT INTO typle_auth_accounts (id, account_id, provider_id, user_id, password, created_at, updated_at)
            VALUES (?, ?, '$CREDENTIAL', ?, ?, ?, ?)""", generateId(32), userId, userId, hash, created, created)
    }

    /**
     * Makes the user and its password in one transaction, as signUpEmail does. Throws UserNotCreated when the user's own row
     * is the one that fails.
     */
    fun createUser(id: String, name: String, email: String, hash: String) = db.transaction { c ->
        val created = dateNow().toSql()
        try {
            c.execute("INSERT INTO typle_auth_users (id, name, email, email_verified, created_at, updated_at) VALUES (?, ?, ?, false, ?, ?)", id, name, email, created, created)
        } catch (error: Exception) {
            throw UserNotCreated(error)
        }
        insertCredential(c, id, hash)
    }

    /** Marks the user's address as confirmed; false when there is no such user (any more). */
    fun confirmUser(userId: String): Boolean =
        db.withConnection { it.update("UPDATE typle_auth_users SET email_verified = true, updated_at = ? WHERE id = ?", dateNow().toSql(), userId) } > 0

    /**
     * resetCredentialPassword: in one transaction it spends the verification row, ends the user's sessions and sets the
     * password. False, and nothing changes, when the row is gone.
     */
    fun resetPassword(identifier: String, userId: String, hash: String): Boolean = db.transaction { c ->
        if (c.update("DELETE FROM typle_auth_verifications WHERE identifier = ?", identifier) == 0) return@transaction false
        c.execute("DELETE FROM typle_auth_sessions WHERE user_id = ?", userId)
        if (setPassword(c, userId, hash) == 0) insertCredential(c, userId, hash)
        true
    }

    private fun setPassword(c: Connection, userId: String, hash: String) = c.update(
        "UPDATE typle_auth_accounts SET password = ?, updated_at = ? WHERE user_id = ? AND provider_id = '$CREDENTIAL' AND account_id = ?",
        hash, dateNow().toSql(), userId, userId,
    )

    /**
     * The write of changePassword with revokeOtherSessions: in one transaction it ends every session of the user, sets the
     * password and starts a new session.
     */
    fun changePassword(userId: String, hash: String, expiresAt: Instant, ip: String, userAgent: String): SessionRow = db.transaction { c ->
        c.execute("DELETE FROM typle_auth_sessions WHERE user_id = ?", userId)
        setPassword(c, userId, hash)
        DatabaseAuthStore.insertSession(c, userId, expiresAt, ip, userAgent)
    }

    // Who gets the weekly report mail (src/server/weeklyReportSettings.ts and weeklyReportRun.ts).

    /** Whether owner gets the report: on unless it was turned off. */
    fun reportEnabled(owner: String): Boolean = db.withConnection { c ->
        c.query("SELECT enabled FROM typle_weekly_reports WHERE owner_id = ?", owner) { rows -> if (rows.next()) rows.getBoolean(1) else true }
    }

    /**
     * saveReportSetting: saves the language and time zone of owner, and enabled unless it is null, and answers whether the
     * report is on. week is the latest that is over; a new row, or one turned on again, counts it as done. A null timeZone
     * keeps the saved one, or takes UTC.
     */
    fun saveReport(owner: String, enabled: Boolean?, locale: String, timeZone: String?, week: LocalDate): Boolean = db.withConnection { c ->
        c.query("""INSERT INTO typle_weekly_reports AS r (owner_id, enabled, locale, time_zone, last_week)
            VALUES (?, COALESCE(?::boolean, true), ?, COALESCE(?::text, 'UTC'), ?)
            ON CONFLICT (owner_id) DO UPDATE SET
              enabled = COALESCE(?::boolean, r.enabled), locale = EXCLUDED.locale, time_zone = COALESCE(?::text, r.time_zone),
              last_week = CASE WHEN ?::boolean AND NOT r.enabled THEN GREATEST(r.last_week, EXCLUDED.last_week) ELSE r.last_week END
            RETURNING r.enabled""", owner, enabled, locale, timeZone, week.toString(), enabled, timeZone, enabled) { rows ->
            rows.next()
            rows.getBoolean(1)
        }
    }

    /** stopReports: turns off the report whose mail carried token, a UUID; an unknown one changes nothing. */
    fun stopReports(token: String) = db.withConnection { it.execute("UPDATE typle_weekly_reports SET enabled = false WHERE stop_token = ?::uuid", token) }

    /**
     * The accounts with the report on and a confirmed address whose latest week done with is before latest, the ones waiting
     * longest first.
     */
    fun dueReports(latest: LocalDate): List<DueReport> = db.withConnection { c ->
        c.query("""SELECT r.owner_id, u.email, r.locale, r.time_zone, r.stop_token::text, r.last_week
            FROM typle_weekly_reports r JOIN typle_auth_users u ON u.id = r.owner_id
            WHERE r.enabled AND r.last_week < ? AND starts_with(r.owner_id, '$EMAIL_ACCOUNT_PREFIX') AND u.email_verified
            ORDER BY r.last_week, r.created_at""", latest.toString()) { rows ->
            val due = ArrayList<DueReport>()
            while (rows.next()) {
                due += DueReport(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getString(5), LocalDate.parse(rows.getString(6)))
            }
            due
        }
    }

    /** Moves owner from one week to another; false when another run did already or the report was turned off. */
    fun moveReport(owner: String, from: LocalDate, to: LocalDate): Boolean = db.withConnection {
        it.update("UPDATE typle_weekly_reports SET last_week = ? WHERE owner_id = ? AND enabled AND last_week = ?", to.toString(), owner, from.toString())
    } > 0

    /** The saved workspace of owner, for its report; null when nothing is saved. */
    fun workspace(owner: String): SavedWorkspace? = db.withConnection { Workspace.readSavedWorkspace(it, owner) }
}
