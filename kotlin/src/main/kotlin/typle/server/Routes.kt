package typle.server

import typle.auth.Limiter
import typle.auth.ProviderFetch
import typle.auth.pathAllowed
import typle.lib.jsObject
import typle.mail.Mailer
import java.net.http.HttpClient
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// The routes of src/app/api/{health,workspace,workspace/records}/route.ts, behind the comparison's gate, with the headers
// next.config.mjs adds to every answer and the x-typle-backend header that says this backend answered.

class Backend(
    private val compare: Boolean,
    private val open: () -> Database?,
    private val settings: () -> LoginSettings?,
    /** The rows of Better Auth's internal adapter: the database's, replaced by the tests. */
    private val authStore: () -> AuthStore? = { open()?.let(::DatabaseAuthStore) },
    private val now: () -> Instant = Instant::now,
    /** Where a failure of /api/auth is told, with the operation that failed (such as "auth.get-session"). */
    private val report: (Request, Throwable, String) -> Unit = Report::failure,
    /** Called once when the demo login makes the demo user: the demo account gets its sample (fromEnv wires the demo reset). */
    private val demoCreated: (() -> Unit)? = null,
    /** The workspaces the demo reset writes: the database's, replaced by the tests. */
    private val workspaces: () -> WorkspaceStore? = { open()?.let(::DatabaseWorkspaceStore) },
    /** CRON_SECRET and DEMO_LOGIN, which /api/demo/reset reads from the environment, whether or not AUTH_URL is valid. */
    private val cronSecret: () -> String = { settings()?.cronSecret ?: "" },
    private val demoLogin: () -> Boolean = { settings()?.demoLogin ?: false },
    /** The client the login callback fetches from its provider with, following no redirect: the tests' fakes are local. */
    private val providerHttp: HttpClient = ProviderFetch.defaultClient,
    /** What sends the mails; null while RESEND_API_KEY or TYPLE_MAIL_FROM is not set: then there is no email login and no weekly report. */
    private val mailer: Mailer? = null,
    /** The rows of the email login and the weekly report. */
    private val emailStore: () -> EmailStore? = { open()?.let(::EmailStore) },
    /** Runs the sending of a login's mail beside the answer. */
    private val background: (() -> Unit) -> Unit = { work -> Thread.ofVirtual().start(work) },
) {
    companion object {
        const val BACKEND_HEADER = "x-typle-backend"

        /** The headers next.config.mjs applies to every path (and to /api paths, the CSP), in its order. */
        private val securityHeaders = listOf(
            "X-Frame-Options" to "DENY",
            "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "strict-origin-when-cross-origin",
            "Permissions-Policy" to "camera=(), microphone=(), geolocation=()",
            "Content-Security-Policy" to "frame-ancestors 'none'; base-uri 'self'; object-src 'none'",
        )

        fun fromEnv(env: Map<String, String>): Backend {
            val database by lazy { Database.fromEnv(env) }
            val login = LoginSettings.read(env)
            // The mails being sent when the server is told to stop get a few seconds to go.
            val mails = Executors.newVirtualThreadPerTaskExecutor()
            Runtime.getRuntime().addShutdownHook(Thread { mails.shutdown(); mails.awaitTermination(10, TimeUnit.SECONDS) })
            return Backend(
                env["TYPLE_BACKEND_COMPARE"] == "1", { database }, { login },
                // The demo login puts the sample in the account it makes (resetDemoWorkspace of src/server/demoReset.ts).
                demoCreated = { database?.let { DemoReset.reset(DatabaseAuthStore(it), DatabaseWorkspaceStore(it), Instant.now()) } },
                cronSecret = { env["CRON_SECRET"] ?: "" }, demoLogin = { env["DEMO_LOGIN"] == "1" },
                mailer = Mailer.fromEnv(env), background = { work -> mails.execute(work) },
            )
        }
    }

    /** Better Auth's rate limiter: one for the process, shared by every request (it is thread-safe). */
    private val limiter = Limiter(now)

    /** The answer to request, with the headers every answer carries. */
    fun handle(request: Request): Response {
        val response = route(request)
        response.headers.addAll(securityHeaders)
        response.headers.add(BACKEND_HEADER to "kotlin")
        return response
    }

    private fun route(request: Request): Response {
        // Outside the comparison nothing is served, so a deployment without TYPLE_BACKEND_COMPARE=1 reads and writes nothing.
        if (!compare) return notFound()
        // An /api/auth path is answered only where pathAllowed says so (the authPaths plugin of src/server/authPaths.ts); the
        // handlers of the allowed ones not yet added are 404 too. The rate limit of /api/auth comes before pathAllowed, as
        // Better Auth's onRequest runs it before the plugins' own, and counts a path that is then refused with 404 too.
        if (request.path.startsWith("/api/auth/")) {
            val login = settings()
            // Without login settings (no http(s) AUTH_URL) Better Auth does not start, so nothing is counted.
            if (login != null) rateLimit(limiter, request, login.nodeEnv)?.let { return it }
            if (!pathAllowed(request.method, request.path, login?.localLogin ?: false, login?.demoLogin ?: false, mailer != null)) return notFound()
            return AuthRoutes(login, authStore(), now, report, demoCreated, providerHttp, mailer?.let { EmailLogin(emailStore(), it, background) }).answer(request) ?: notFound()
        }
        return when (request.path) {
            "/api/health" -> when (request.method) {
                "GET" -> checkHealth(request)
                "HEAD" -> Answers.withoutBody(checkHealth(request))
                else -> Answers.methodNotAllowed(listOf("GET", "HEAD"))
            }
            "/api/workspace" -> when (request.method) {
                "GET", "PUT" -> Workspace.answerWorkspace(request, open, settings)
                "HEAD" -> Answers.withoutBody(Workspace.answerWorkspace(request.asGet(), open, settings))
                else -> Answers.methodNotAllowed(listOf("GET", "HEAD", "PUT"))
            }
            "/api/workspace/records" -> when (request.method) {
                "POST", "DELETE" -> Workspace.answerRecords(request, open, settings)
                else -> Answers.methodNotAllowed(listOf("POST", "DELETE"))
            }
            "/api/account/signout-everywhere" -> when (request.method) {
                "POST" -> AccountApi.signOutEverywhere(request, settings(), authStore(), now(), report)
                else -> Answers.methodNotAllowed(listOf("POST"))
            }
            "/api/demo/reset" -> when (request.method) {
                "GET" -> DemoReset.answer(request, cronSecret(), demoLogin(), authStore, workspaces, now(), report)
                else -> Answers.methodNotAllowed(listOf("GET"))
            }
            "/api/account/weekly-report" -> when (request.method) {
                "GET", "PUT" -> weeklyReports().setting(request)
                else -> Answers.methodNotAllowed(listOf("GET", "PUT"))
            }
            "/api/weekly-report/send" -> when (request.method) {
                "GET" -> weeklyReports().send(request, cronSecret())
                else -> Answers.methodNotAllowed(listOf("GET"))
            }
            "/api/unsubscribe" -> weeklyReports().unsubscribe(request)
            else -> notFound()
        }
    }

    private fun weeklyReports() = WeeklyReports(settings(), mailer, emailStore, { open()?.let(Account::databaseSessions) }, now(), report)

    private fun notFound() = Answers.reply(404, jsObject("error" to "notFound"))

    /** src/server/health.ts: 200 once the database answers within 5 seconds, 503 databaseUnavailable otherwise. */
    private fun checkHealth(request: Request): Response {
        try {
            val db = open() ?: throw IllegalStateException("DATABASE_URL is not set")
            db.ping()
        } catch (error: Throwable) {
            System.err.println("GET /api/health: $error")
            return Answers.refuse(503, "databaseUnavailable")
        }
        return Answers.reply(200, jsObject("status" to "ok"))
    }
}
