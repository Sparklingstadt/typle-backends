package typle.server

import typle.auth.CachePayload
import typle.auth.CallbackErrors
import typle.auth.Github
import typle.auth.GithubNoAccountId
import typle.auth.GithubNoUser
import typle.auth.LOCAL_SESSION
import typle.auth.PROVIDER_GITHUB
import typle.auth.PROVIDER_SID
import typle.auth.RemoteKeys
import typle.auth.Sid
import typle.auth.SidDiscovery
import typle.auth.StateData
import typle.auth.StateSecurityMismatch
import typle.auth.UserRow
import typle.auth.accountEmail
import typle.auth.accountIdFromEmail
import typle.auth.appendQueryParams
import typle.auth.callbackUrl
import typle.auth.parseStateData
import typle.auth.queryValues
import typle.auth.reloginExpire
import typle.auth.stateCookie
import typle.auth.stateIdentifier
import java.time.Instant

// server/internal/web/auth_callback.go: GET /api/auth/callback/<provider> (callbackOAuth of better-auth/dist/api/routes/
// callback.mjs), the end of a GitHub or Sparklingstadt ID login.

/** The names of the callback's query schema: each an optional string. */
private val callbackParams = listOf("code", "error", "device_id", "error_description", "state", "user", "iss")

/**
 * The user info a provider's callback gives handleOAuthUserInfo: the account ID, the user's address (made up from its
 * id, as the providers of typle-r give it), its name, the account's scope, and the image (null: none, which leaves the
 * user's as it is).
 */
private class CallbackUser(val accountId: String, val email: String, val name: String, val scope: String, val image: String?)

/**
 * GET /api/auth/callback/<provider> for typle-r's GitHub and Sparklingstadt ID logins. Every answer but a 500 is a
 * redirect (302, an empty JSON body), with the cookies the endpoint set kept, as Better Auth keeps those of an APIError.
 * In Better Auth's order:
 *
 *  - the query schema (a name given twice: ?error=invalid_callback_request at the error page);
 *  - no state: state_not_found;
 *  - parseState (parseGenericState of better-auth/dist/state.mjs, with storeStateStrategy "database"): the verification
 *    row of the state (none: state_mismatch), its JSON (that does not parse: internal_server_error), its oauthState and
 *    the signed state cookie (another: state_mismatch at the state's errorURL), then the state cookie removed and the
 *    row deleted (only once the cookie checks out), then its end (passed: state_mismatch);
 *  - from here a failure goes to the state's errorURL (or the error page): the provider's error, no code (no_code), a
 *    provider that is not configured (oauth_provider_not_found);
 *  - exchangeOAuthCallback: the code for tokens and the user info (github: Github.exchangeCode and fetchUser; sid: the
 *    iss of the redirect, Sid.exchangeCode and the ID token checked against the ID server's keys, then Sid.user);
 *  - handleOAuthUserInfo (better-auth/dist/oauth2/link-account.mjs) with accountLinking off and the profile copied onto
 *    the user at each sign-in (overrideUserInfoOnSignIn), through typle-r's databaseHooks: the account row's user, or a
 *    new user and account (none when a user already has the address: account_not_linked), and a session of 30 days;
 *  - setSessionCookie, then sidRelogin's after hook (src/server/sidLogin.ts), which removes the relogin cookie of a
 *    Sparklingstadt ID login that made a session, and the redirect to newUserCallbackURL (a new user) or callbackURL.
 */
internal fun AuthRoutes.oauthCallback(request: Request, provider: String): Response {
    val settings = ready(request)
    val store = store ?: run {
        report(request, IllegalStateException("no database to read the login's state from"), "auth.callback")
        return AuthAnswer().empty(500)
    }
    val answer = AuthAnswer()
    val errorPage = settings.origin + "/signin"

    // An error that is no APIError: better-call answers 500 without a body, dropping the headers.
    fun failed(error: Throwable): Response {
        report(request, error, "auth.callback")
        return AuthAnswer().empty(500)
    }

    // A redirect to errorURL with ?error=code (and error_description when not empty), as redirectOnError does; an
    // errorURL that is no URL makes appendQueryParams throw a TypeError: 500.
    fun redirect(errorURL: String, code: String, description: String = ""): Response {
        val params = ArrayList<Pair<String, String>>()
        params += "error" to code
        if (description.isNotEmpty()) params += "error_description" to description
        val location = try {
            appendQueryParams(errorURL, params)
        } catch (error: IllegalArgumentException) {
            return failed(error)
        }
        answer.header("Location", location)
        return answer.json(302, "")
    }

    val query = HashMap<String, String>()
    for (name in callbackParams) {
        val values = queryValues(request.query, name)
        if (values.size > 1) return redirect(errorPage, CallbackErrors.INVALID_CALLBACK_REQUEST)
        values.firstOrNull()?.let { query[name] = it }
    }
    val state = query["state"] ?: ""
    if (state.isEmpty()) return redirect(errorPage, CallbackErrors.STATE_NOT_FOUND)

    // parseState. Any error but a StateError is internal_server_error at the error page.
    val identifier = stateIdentifier(state)
    val value = try {
        store.findVerification(identifier)
    } catch (error: Exception) {
        report(request, error, "auth.callback")
        return redirect(errorPage, CallbackErrors.INTERNAL_SERVER)
    } ?: return redirect(errorPage, CallbackErrors.STATE_MISMATCH)
    // The StateError's errorURL || the error page (an empty errorURL is the error page too).
    fun errorUrlOf(data: StateData) = data.errorURL?.ifEmpty { null } ?: errorPage
    val data = try {
        parseStateData(value, state)
    } catch (mismatch: StateSecurityMismatch) {
        return redirect(errorUrlOf(mismatch.data), CallbackErrors.STATE_MISMATCH)
    } catch (error: IllegalArgumentException) {
        report(request, error, "auth.callback")
        return redirect(errorPage, CallbackErrors.INTERNAL_SERVER)
    }
    val cookie = stateCookie(settings.secure)
    val signed = Account.parseCookies(request.header("Cookie") ?: "")[cookie.name]?.let { Sessions.token(it, settings.secret) }
    if (signed == null || signed != state) return redirect(errorUrlOf(data), CallbackErrors.STATE_MISMATCH)
    answer.expire(cookie)
    try {
        store.deleteVerification(identifier)
    } catch (error: Exception) {
        report(request, error, "auth.callback")
        return redirect(errorPage, CallbackErrors.INTERNAL_SERVER)
    }
    val now = now()
    if (data.expiresAt < now.toEpochMilli()) return redirect(errorUrlOf(data), CallbackErrors.STATE_MISMATCH)
    val errorURL = errorUrlOf(data)

    query["error"]?.ifEmpty { null }?.let { return redirect(errorURL, it, query["error_description"] ?: "") }
    val code = query["code"] ?: ""
    if (code.isEmpty()) return redirect(errorURL, CallbackErrors.NO_CODE)

    // The provider and exchangeOAuthCallback.
    val redirectUri = callbackUrl(settings.origin, provider)
    val github = settings.github
    val sid = settings.sid
    val user: CallbackUser
    when {
        provider == PROVIDER_GITHUB && github != null -> {
            val (accessToken, scope) = Github.exchangeCode(providerHttp, settings.githubEndpoints.token, github, code, data.codeVerifier, redirectUri)
                ?: return redirect(errorURL, CallbackErrors.INVALID_CODE)
            val profile = try {
                Github.fetchUser(providerHttp, settings.githubEndpoints.user, accessToken)
            } catch (error: GithubNoUser) {
                return redirect(errorURL, CallbackErrors.UNABLE_TO_GET_USER_INFO)
            } catch (error: GithubNoAccountId) {
                return redirect(errorURL, CallbackErrors.UNABLE_TO_GET_USER_INFO)
            } catch (error: Exception) {
                return failed(error)
            }
            val (id, name, image) = Github.user(profile)
            user = CallbackUser(profile.accountId, accountEmail(id), name, scope, if (profile.avatarUrl != null) image else null)
        }
        provider == PROVIDER_SID && sid != null -> {
            val discovery = try {
                SidDiscovery.load(sid.issuer, http)
            } catch (error: Exception) {
                // genericOAuth skips a provider whose discovery fails: it is not found.
                report(request, error, "auth.callback.discovery")
                return redirect(errorURL, CallbackErrors.PROVIDER_NOT_FOUND)
            }
            // RFC 9207: the iss the ID server sends back must be its issuer. requireIdTokenVerification binds the ID token
            // to the login by the state's nonce.
            val iss = query["iss"] ?: ""
            if (iss.isNotEmpty() && iss != discovery.issuer) return redirect(errorURL, CallbackErrors.ISSUER_MISMATCH)
            val nonce = data.idTokenNonce ?: ""
            if (nonce.isEmpty()) return redirect(errorURL, CallbackErrors.NONCE_BINDING_MISSING)
            val (idToken, scope) = try {
                Sid.exchangeCode(providerHttp, discovery.tokenEndpoint, sid, code, data.codeVerifier, redirectUri)
            } catch (error: Exception) {
                return redirect(errorURL, CallbackErrors.INVALID_CODE)
            }
            // getUserInfo: an ID token that does not check out (a key set that cannot be fetched among the reasons), or
            // whose claims sidAccountInfo refuses, gives no user. An OpenID provider's algorithms are the discovery's.
            val claims = try {
                if (idToken.isEmpty()) throw IllegalStateException("auth: the token answer has no ID token")
                RemoteKeys.verify(providerHttp, discovery.jwksUri, idToken, discovery.issuer, sid.id, nonce, now, discovery.signingAlgs)
            } catch (error: Exception) {
                return redirect(errorURL, CallbackErrors.UNABLE_TO_GET_USER_INFO)
            }
            val (id, name) = try {
                Sid.user(claims)
            } catch (error: Exception) {
                return redirect(errorURL, CallbackErrors.UNABLE_TO_GET_USER_INFO)
            }
            user = CallbackUser(claims["sub"] as String, accountEmail(id), name, scope, null)
        }
        else -> return redirect(errorURL, CallbackErrors.PROVIDER_NOT_FOUND)
    }
    if (data.callbackURL.isEmpty()) return redirect(errorURL, CallbackErrors.NO_CALLBACK_URL)

    // handleOAuthUserInfo. A query of the account or the user that fails is internal_server_error at the error page; a
    // write that fails is an error that is no APIError (500), but for the new user and account, whose failure is
    // unable_to_create_user.
    val email = user.email.lowercase()
    val linkedTo = try {
        store.findAccount(provider, user.accountId)
    } catch (error: Exception) {
        report(request, error, "auth.callback")
        return redirect(errorPage, CallbackErrors.INTERNAL_SERVER)
    }
    val register = linkedTo == null
    var row: UserRow
    if (linkedTo != null) {
        row = try {
            store.findUser(linkedTo)
        } catch (error: Exception) {
            report(request, error, "auth.callback")
            return redirect(errorPage, CallbackErrors.INTERNAL_SERVER)
        } ?: return redirect(errorURL, CallbackErrors.UNABLE_TO_LINK_ACCOUNT) // an account row of no user (orphaned)
        // The account row is updated with the fresh tokens, which typle-r's hook clears; then the provider's name and
        // image are copied onto the user, which typle-r's hook keeps from changing the address or blanking the name.
        try {
            store.updateAccountOnSignIn(provider, user.accountId)
            store.updateUserProfile(row.id, user.name, user.image)
            store.findUser(row.id)?.let { row = it }
        } catch (error: Exception) {
            return failed(error)
        }
    } else {
        val taken = try {
            store.findUserByEmail(email)
        } catch (error: Exception) {
            report(request, error, "auth.callback")
            return redirect(errorPage, CallbackErrors.INTERNAL_SERVER)
        }
        // A user of this address without this account: accountLinking is off, so "account not linked".
        if (taken) return redirect(errorURL, CallbackErrors.ACCOUNT_NOT_LINKED)
        // typle-r's user-create hook takes the id back from the made-up address, and throws when it makes none.
        val id = accountIdFromEmail(email) ?: return redirect(errorURL, CallbackErrors.UNABLE_TO_CREATE_USER)
        row = try {
            store.createOAuthUser(UserRow(id = id, name = user.name, email = accountEmail(id), emailVerified = true, image = user.image,
                createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH), provider, user.accountId, user.scope)
        } catch (error: Exception) {
            report(request, error, "auth.callback")
            return redirect(errorURL, CallbackErrors.UNABLE_TO_CREATE_USER)
        }
    }
    // A session of session.expiresIn (30 days), as the local login's.
    try {
        val started = store.createSession(row.id, now.plus(LOCAL_SESSION), sessionAddress(request, settings), request.header("User-Agent") ?: "")
        setSessionCookies(request, answer, settings, CachePayload(started, row), now)
    } catch (error: Exception) {
        return failed(error)
    }
    if (provider == PROVIDER_SID && hasReloginCookie(request)) answer.set(reloginExpire(settings.secure))
    answer.header("Location", if (register && !data.newUserURL.isNullOrEmpty()) data.newUserURL else data.callbackURL)
    return answer.json(302, "")
}
