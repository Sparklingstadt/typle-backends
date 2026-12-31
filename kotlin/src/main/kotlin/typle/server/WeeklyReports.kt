package typle.server

import typle.auth.EmailLimits
import typle.auth.isEmailAccount
import typle.auth.queryValues
import typle.lib.Catalog
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.Undefined
import typle.lib.WeeklyReport
import typle.lib.WorkspaceDocuments
import typle.lib.jsObject
import typle.mail.Locales
import typle.mail.MailRefused
import typle.mail.Mailer
import typle.mail.ReportLinks
import typle.mail.WeeklyMail
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

// server/internal/web/weekly_report.go: the weekly report mail, who gets it (src/server/weeklyReportSettings.ts) and the
// daily run that sends it (src/server/weeklyReportRun.ts).

/** mailer is null where the app sends no mail: then there is no weekly report either (404). store is null without a database. */
class WeeklyReports(
    private val settings: LoginSettings?, private val mailer: Mailer?, private val store: () -> EmailStore?, private val sessions: () -> SessionSource?,
    private val now: Instant, private val report: (Request, Throwable, String) -> Unit,
) {
    companion object {
        /** How long a run begins with new accounts (BUDGET_MS), under the route's maxDuration of 300 s. */
        val BUDGET: Duration = Duration.ofSeconds(240)
        private val stopToken = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    }

    private fun database() = store() ?: throw IllegalStateException("no database to keep the reports in")

    /**
     * /api/account/weekly-report (answerReportSetting): GET reads whether the signed-in account gets the report, PUT saves
     * the time zone and the language of the screen, and enabled when it is given. 403 for the other logins.
     */
    fun setting(request: Request): Response {
        if (mailer == null) return Answers.refuse(404, "notFound")
        if (settings == null) return Answers.refuse(503, "authUnavailable")
        val write = request.method == "PUT"
        if (write && (!RequestChecks.sameOrigin(request, settings.origin) || !RequestChecks.jsonContent(request))) return Answers.refuse(403, "forbiddenRequest")
        val owner = when (val account = Account.signedIn(request, sessions(), settings, fresh = false, now = now)) {
            is Account.Refusal -> return account.response
            is Account.User -> account.user.sub
        }
        if (!isEmailAccount(owner)) return Answers.refuse(403, "forbiddenRequest")
        val change = if (write) readChange(request) ?: return Answers.refuse(400, "invalidWorkspace") else null
        return try {
            val db = database()
            val on = if (change == null) db.reportEnabled(owner) else db.saveReport(
                owner, change.enabled, Locales.of(request.header("Cookie")), change.timeZone, WeeklyReport.lastEndedWeek(now, change.zone),
            )
            Answers.reply(200, jsObject("enabled" to on))
        } catch (error: Exception) {
            report(request, error, "weeklyReport.setting")
            Answers.refuse(503, "databaseUnavailable")
        }
    }

    /** The body of a PUT. timeZone is null, and zone UTC, for one that is not known. */
    private class Change(val enabled: Boolean?, val timeZone: String?, val zone: ZoneId)

    /**
     * readChange: exactly timeZone, and enabled when it is to change; null for anything else. A time zone that is not known
     * is taken only with enabled: turning the report off must work in every browser.
     */
    private fun readChange(request: Request): Change? {
        val fields = try {
            val body = request.body()
            if (body.size > Workspace.MAX_BODY_BYTES) null else JsonParser.parse(Workspace.decodeBody(body)) as? JsObject
        } catch (_: Exception) { null } ?: return null
        if (fields.keys.any { it != "timeZone" && it != "enabled" }) return null
        val name = fields["timeZone"] as? String ?: return null
        val enabled = if (fields.containsKey("enabled")) fields["enabled"] as? Boolean ?: return null else null
        val zone = WeeklyReport.timeZone(name) ?: return if (enabled == null) null else Change(enabled, null, ZoneOffset.UTC)
        return Change(enabled, name, zone)
    }

    /**
     * /api/unsubscribe?token=… (answerUnsubscribe), the List-Unsubscribe URL of the mail. A mail program POSTs to it by itself
     * (RFC 8058), so it asks for neither the app's Origin nor a session: the token is the permission, and all it can do is
     * stop these mails. GET changes nothing and leads to the page with the button.
     */
    fun unsubscribe(request: Request): Response {
        if (mailer == null) return Answers.refuse(404, "notFound")
        if (request.method != "GET" && request.method != "POST") return Answers.methodNotAllowed(listOf("GET", "POST"))
        val token = queryValues(request.query, "token").firstOrNull() ?: ""
        if (!stopToken.matches(token)) return Answers.refuse(400, "forbiddenRequest")
        val headers = mutableListOf("Cache-Control" to "private, no-store")
        if (request.method == "GET") return Response(303, headers.apply { add("Location" to "/unsubscribe#token=$token") }, null)
        try {
            database().stopReports(token)
        } catch (error: Exception) {
            report(request, error, "weeklyReport.unsubscribe")
            return Answers.refuse(503, "databaseUnavailable")
        }
        return Response(200, headers, null)
    }

    /** What a run did (RunResult): mails sent, weeks without practice, accounts that failed, and whether some were left for the next run. */
    private class Run(var sent: Int = 0, var empty: Int = 0, var failed: Int = 0, var left: Boolean = false)

    /**
     * GET /api/weekly-report/send (answerWeeklyReports), which Vercel Cron calls every day with
     * `Authorization: Bearer <CRON_SECRET>`: 401 without that secret, 404 where the app sends no mail, else the run.
     */
    fun send(request: Request, cronSecret: String): Response {
        if (!DemoReset.cronAuthorized(request.header("Authorization"), cronSecret)) return Answers.refuse(401, "loginRequired")
        if (mailer == null) return Answers.refuse(404, "notFound")
        return try {
            if (settings == null) throw IllegalStateException("AUTH_URL must be an http(s) URL")
            val run = run(request, database(), mailer, settings.origin)
            Answers.reply(200, jsObject("sent" to run.sent, "empty" to run.empty, "failed" to run.failed, "left" to run.left))
        } catch (error: Exception) {
            report(request, error, "weeklyReport.send")
            Answers.refuse(503, "databaseUnavailable")
        }
    }

    /**
     * sendWeeklyReports: mails the latest week that is over where the reader is, to those who have not had it, so the time
     * zones behind Japan, the mails over the day's cap and those Resend refused are left to the next run.
     */
    private fun run(request: Request, db: EmailStore, mailer: Mailer, origin: String): Run {
        val until = System.nanoTime() + BUDGET.toNanos()
        val run = Run()
        // No time zone is more than a day ahead of UTC, so no week that is over anywhere starts later than this.
        for (account in db.dueReports(LocalDate.ofInstant(now, ZoneOffset.UTC).minusDays(6))) {
            try {
                val zone = WeeklyReport.timeZone(account.timeZone) ?: throw IllegalStateException("a saved time zone is not known")
                val week = WeeklyReport.lastEndedWeek(now, zone)
                if (week <= account.lastWeek) continue
                if (System.nanoTime() >= until || !mail(db, mailer, origin, account, week, zone, run)) {
                    run.left = true
                    break
                }
            } catch (error: Exception) {
                run.failed++
                // Only the kind of error: its message may quote the account's data.
                report(request, if (error is MailRefused) error else Exception(error.javaClass.simpleName), "weeklyReport.mail")
                if (error is MailRefused && error.status == 429) {
                    run.left = true
                    break
                }
            }
        }
        return run
    }

    /** Mails account its report of week, and counts what it did in run. False when the mails of the day are used up. */
    private fun mail(db: EmailStore, mailer: Mailer, origin: String, account: DueReport, week: LocalDate, zone: ZoneId, run: Run): Boolean {
        val figures = reportOf(db, account.owner, week, zone)
        if (figures == null) {
            if (db.moveReport(account.owner, account.lastWeek, week)) run.empty++
            return true
        }
        val mail = WeeklyMail.of(figures, account.locale,
            ReportLinks("$origin/home", "$origin/unsubscribe#token=${account.stopToken}", "$origin/api/unsubscribe?token=${account.stopToken}"))
        val daily = EmailLimits.weeklyDaily(mailer.scope, now)
        if (!db.countHit(daily, now)) return false
        // Taken before the mail goes, so that two runs at once cannot both send it.
        if (!db.moveReport(account.owner, account.lastWeek, week)) {
            db.undoHit(daily.key, now)
            return true
        }
        try {
            mailer.send(account.email, mail)
        } catch (error: MailRefused) {
            // Not sent for certain: the next day's run tries again. After any other failure it may have arrived, and a week
            // that is missing once is better than one that comes twice.
            db.moveReport(account.owner, week, account.lastWeek)
            throw error
        }
        run.sent++
        return true
    }

    /** The report of an account's saved data; null when nothing was practised in the week. */
    private fun reportOf(db: EmailStore, owner: String, week: LocalDate, zone: ZoneId): WeeklyReport? {
        val saved = db.workspace(owner) ?: return null
        // As the app reads it: a followed pack is saved without its words.
        val document = WorkspaceDocuments.decode(saved.lists, saved.packs, saved.devices, saved.interests ?: Undefined)
        return WeeklyReport.of(Catalog.followed(document.library).lists, week, zone)
    }
}
