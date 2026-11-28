package typle.server

import typle.auth.AuthCookies
import typle.auth.Cookie
import typle.auth.reloginAfterSignOutEverywhere
import java.time.Instant

// src/server/accountApi.ts: the account's own request (/api/account), signing out of every device, with the relogin
// cookie of withSidRelogin (src/server/sidLogin.ts).

object AccountApi {
    /** A Set-Cookie value that removes the cookie from the browser (`expired` of accountApi.ts). */
    private fun expired(c: Cookie): String =
        "${c.name}=; Path=${c.path}; Max-Age=0${if (c.httpOnly) "; HttpOnly" else ""}${if (c.secure) "; Secure" else ""}; SameSite=Lax"

    /** The sessions of an AuthStore as Account.signedIn reads them: the row and its user's, while it has not ended. */
    private fun sessionsOf(store: AuthStore) = SessionSource { token, now ->
        store.findSession(token)?.takeIf { it.session.expiresAt >= now }?.let { Session(it.user.id, it.user.name, it.user.image ?: "") }
    }

    /**
     * POST /api/account/signout-everywhere (answerSignOutEverywhere): deletes every session of the account (Better Auth's
     * tables) and removes the cookies of this browser. It needs the app's own Origin (sameOrigin, not Better Auth's
     * validateOrigin) and a session that is itself alive, and the cookies are kept when the sessions cannot be deleted,
     * so that the user can try again. Another device may still read as signed in until its cookie cache
     * (COOKIE_CACHE_SECONDS) runs out. The order: 503 without the login settings, (405 is answered before this), 403 from
     * another origin, the session read from its row, 403 for the demo account, the deletion, then 204.
     */
    fun signOutEverywhere(request: Request, settings: LoginSettings?, store: AuthStore?, now: Instant, report: (Request, Throwable, String) -> Unit): Response {
        if (settings == null) return Answers.refuse(503, "authUnavailable")
        if (!RequestChecks.sameOrigin(request, settings.origin)) return Answers.refuse(403, "forbiddenRequest")
        // Not from the cookie cache: a session that was revoked must not end the owner's other logins.
        val user = when (val result = Account.signedIn(request, store?.let(::sessionsOf), settings, fresh = true, now = now)) {
            is Account.Refusal -> return result.response
            is Account.User -> result.user
        }
        // The demo account is shared: ending its sessions would sign every other visitor out.
        if (user.sub == Account.DEMO_ACCOUNT_ID) return Answers.refuse(403, "demoAccount")
        try {
            (store ?: throw IllegalStateException("no database to delete the sessions from")).deleteUserSessions(user.sub)
        } catch (error: Exception) {
            report(request, error, "session.revoke")
            return Answers.refuse(503, "databaseUnavailable")
        }
        val names = AuthCookies.of(settings.secure, settings.cookieCacheSeconds)
        return Response(
            204,
            mutableListOf(
                "Cache-Control" to "private, no-store", "Vary" to "Cookie",
                "Set-Cookie" to expired(names.token), "Set-Cookie" to expired(names.data),
                "Set-Cookie" to reloginAfterSignOutEverywhere(settings.secure),
            ),
            null,
        )
    }
}
