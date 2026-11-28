package typle.server

import typle.auth.AuthorizationRequest
import typle.auth.PROVIDER_GITHUB
import typle.auth.PROVIDER_SID
import typle.auth.RESERVED_AUTHORIZATION_PARAMS
import typle.auth.SID_RELOGIN_COOKIE
import typle.auth.SID_SCOPES
import typle.auth.SidDiscovery
import typle.auth.StateRequest
import typle.auth.authorizationUrl
import typle.auth.callbackUrl
import typle.auth.newState
import typle.auth.setCookie
import typle.auth.stateCookie
import typle.auth.stateIdentifier
import typle.lib.JsArray
import typle.lib.JsObject
import typle.lib.JsonWriter
import typle.lib.jsKeys
import typle.lib.jsObject

// server/internal/web/auth_social.go: POST /api/auth/sign-in/social (signInSocial of better-auth/dist/api/routes/
// sign-in.mjs), the start of a GitHub or Sparklingstadt ID login.

/** BASE_ERROR_CODES.PROVIDER_NOT_FOUND. */
const val PROVIDER_NOT_FOUND = """{"message":"Provider not found","code":"PROVIDER_NOT_FOUND"}"""

/**
 * The body of POST /api/auth/sign-in/social once socialSignInBodySchema accepts it. A null field was not in the body
 * (undefined). idToken is not here: typle-r refuses it before the schema is read.
 */
internal class SocialBody(
    val provider: String,
    val callbackURL: String?,
    val errorCallbackURL: String?,
    val newUserCallbackURL: String?,
    val disableRedirect: Boolean,
    val scopes: List<String>,
    val requestSignUp: Boolean?,
    val loginHint: String,
    val additionalParams: List<Pair<String, String>>,
    val additionalData: JsObject,
)

/**
 * hasReloginCookie of src/server/sidLogin.ts: whether the Cookie header has typle-sid-relogin, whatever its value.
 */
internal fun hasReloginCookie(request: Request): Boolean =
    (request.header("Cookie") ?: "").split(';').any { it.trim().startsWith("$SID_RELOGIN_COOKIE=") }

/**
 * { ...value } as a JS object literal spreads it: an object's own members, an array's elements and a string's UTF-16 units
 * under their indexes; nothing of any other value.
 */
private fun jsSpread(value: Any?): JsObject = when (value) {
    is JsObject -> JsObject(value)
    is JsArray -> JsObject().apply { value.forEachIndexed { i, item -> put(i.toString(), item) } }
    is String -> JsObject().apply { value.forEachIndexed { i, unit -> put(i.toString(), unit.toString()) } }
    else -> JsObject()
}

/**
 * socialSignInBodySchema, its fields checked in its order: callbackURL, newUserCallbackURL, errorCallbackURL, provider
 * (any string), disableRedirect, scopes, requestSignUp, loginHint, additionalParams (a record of strings without
 * RESERVED_AUTHORIZATION_PARAMS) and additionalData (a record). relogin is the before hook of sidRelogin
 * (src/server/sidLogin.ts), which runs ahead of the schema: a Sparklingstadt ID login with the relogin cookie gets
 * additionalParams {...additionalParams, prompt: "login"}. Answers (throws Answered) the 400 VALIDATION_ERROR.
 */
private fun validateSocialBody(body: AuthBody, relogin: Boolean): SocialBody {
    val issues = Validation()
    if (!issues.expectObject(body, false)) issues.answer()
    val fields = body.fields
    issues.expect(fields, "callbackURL", "string")
    issues.expect(fields, "newUserCallbackURL", "string")
    issues.expect(fields, "errorCallbackURL", "string")
    val provider = fields["provider"] as? String
    if (provider == null) issues.add("provider", "Invalid input")
    issues.expect(fields, "disableRedirect", "boolean")

    val scopes = ArrayList<String>()
    if (fields.containsKey("scopes")) {
        when (val value = fields["scopes"]) {
            is JsArray -> value.forEachIndexed { i, scope ->
                if (scope is String) scopes += scope else issues.add("scopes.$i", "Invalid input: expected string, received ${jsType(scope, true)}")
            }
            else -> issues.add("scopes", "Invalid input: expected array, received ${jsType(value, true)}")
        }
    }
    issues.expect(fields, "requestSignUp", "boolean")
    issues.expect(fields, "loginHint", "string")

    val additionalParams = ArrayList<Pair<String, String>>()
    val params: JsObject? = when {
        relogin -> jsSpread(fields["additionalParams"]).apply { put("prompt", "login") }
        !fields.containsKey("additionalParams") -> null
        else -> fields["additionalParams"] as? JsObject
            ?: null.also { issues.add("additionalParams", "Invalid input: expected record, received ${jsType(fields["additionalParams"], true)}") }
    }
    if (params != null) {
        var valid = true
        for (name in jsKeys(params)) {
            val value = params[name]
            if (value is String) {
                additionalParams += name to value
            } else {
                issues.add("additionalParams.$name", "Invalid input: expected string, received ${jsType(value, true)}")
                valid = false
            }
        }
        if (valid && params.keys.any { it in RESERVED_AUTHORIZATION_PARAMS }) {
            issues.add("additionalParams", "additionalParams cannot include reserved OAuth parameters: " + RESERVED_AUTHORIZATION_PARAMS.joinToString(", "))
        }
    }

    var additionalData = JsObject()
    if (fields.containsKey("additionalData")) {
        when (val value = fields["additionalData"]) {
            is JsObject -> additionalData = value
            else -> issues.add("additionalData", "Invalid input: expected record, received ${jsType(value, true)}")
        }
    }
    issues.answer()
    return SocialBody(
        provider = provider!!,
        callbackURL = fields["callbackURL"] as? String,
        errorCallbackURL = fields["errorCallbackURL"] as? String,
        newUserCallbackURL = fields["newUserCallbackURL"] as? String,
        disableRedirect = fields["disableRedirect"] == true,
        scopes = scopes,
        requestSignUp = fields["requestSignUp"] as? Boolean,
        loginHint = fields["loginHint"] as? String ?: "",
        additionalParams = additionalParams,
        additionalData = additionalData,
    )
}

/**
 * POST /api/auth/sign-in/social for typle-r's providers, GitHub (github, when AUTH_GITHUB_ID and AUTH_GITHUB_SECRET are
 * set) and Sparklingstadt ID (sid, through genericOAuth, when AUTH_SID_* are set). In Better Auth's order:
 *
 *  - the body is read and originCheckMiddleware checks the origin and the redirects (post);
 *  - the before hooks: authPaths (src/server/authPaths.ts) refuses a body with an idToken (400), and sidRelogin asks a
 *    Sparklingstadt ID login with the relogin cookie for the password (prompt=login);
 *  - the body schema (400 VALIDATION_ERROR);
 *  - a provider that is not configured, or a Sparklingstadt ID whose discovery document cannot be read, is 404
 *    PROVIDER_NOT_FOUND;
 *  - the state is made (newState): the signed state cookie, then its verification row (a database that fails is 500
 *    without a body or any cookie, as better-call answers an error that is no APIError);
 *  - the answer is { url, redirect } with the provider's authorization URL, also in Location unless disableRedirect.
 */
internal fun AuthRoutes.signInSocial(request: Request): Response {
    val settings = ready(request)
    // Without a database Better Auth (prismaAdapter) does not start either.
    val store = store ?: run {
        report(request, IllegalStateException("no database to keep the login's state in"), "auth.sign-in.social")
        return AuthAnswer().empty(500)
    }
    val body = post(request, settings)
    val fields = body.fields
    if (fields.containsKey("idToken")) return AuthAnswer().json(400, apiError("A login starts at the provider", null))
    val relogin = fields["provider"] == PROVIDER_SID && hasReloginCookie(request)
    val input = validateSocialBody(body, relogin)

    val redirectUri = callbackUrl(settings.origin, input.provider)
    val github = settings.github
    val sid = settings.sid
    var authorization: AuthorizationRequest
    var nonce = false
    when {
        // disableDefaultScope: only the scopes the body asks for.
        input.provider == PROVIDER_GITHUB && github != null -> authorization = AuthorizationRequest(
            endpoint = settings.githubEndpoints.authorize, clientId = github.id, scopes = input.scopes, redirectUri = redirectUri,
            loginHint = input.loginHint, additionalParams = input.additionalParams,
        )
        input.provider == PROVIDER_SID && sid != null -> {
            val discovery = try {
                SidDiscovery.load(sid.issuer, http)
            } catch (error: Exception) {
                // genericOAuth skips a provider whose discovery fails: it is not found.
                report(request, error, "auth.sign-in.social.discovery")
                return AuthAnswer().json(404, PROVIDER_NOT_FOUND)
            }
            // The body's scopes, then the provider's; an OpenID provider is always asked for openid.
            var scopes = input.scopes + SID_SCOPES
            if (discovery.signingAlgs.isNotEmpty() && "openid" !in scopes) scopes = listOf("openid") + scopes
            authorization = AuthorizationRequest(
                endpoint = discovery.authorizationEndpoint, clientId = sid.id, scopes = scopes, redirectUri = redirectUri,
                loginHint = input.loginHint, additionalParams = input.additionalParams,
            )
            // requireIdTokenVerification: the ID token is bound to this login by a nonce.
            nonce = true
        }
        else -> return AuthAnswer().json(404, PROVIDER_NOT_FOUND)
    }

    // c.body?.callbackURL || c.context.options.baseURL
    val callbackURL = input.callbackURL?.ifEmpty { null } ?: settings.origin
    val now = now()
    val (state, data) = newState(StateRequest(
        callbackURL = callbackURL, errorURL = input.errorCallbackURL, newUserURL = input.newUserCallbackURL,
        requestSignUp = input.requestSignUp, additionalData = input.additionalData, nonce = nonce,
    ), now)
    val answer = AuthAnswer()
    answer.set(setCookie(stateCookie(settings.secure), Sessions.sign(state, settings.secret)))
    try {
        store.createVerification(stateIdentifier(state), data.json(), now.plus(typle.auth.STATE_LIFETIME))
    } catch (error: Exception) {
        // generateState returns generateGenericState's promise without awaiting it, so its try/catch never turns the
        // database's error into the APIError "Unable to create verification": the error is no APIError, and better-call's
        // router answers 500 without a body, dropping the headers (the state cookie with them).
        report(request, error, "auth.sign-in.social")
        return AuthAnswer().empty(500)
    }

    authorization = authorization.copy(state = state, codeVerifier = data.codeVerifier, nonce = data.idTokenNonce ?: "")
    val location = try {
        authorizationUrl(authorization)
    } catch (error: IllegalArgumentException) {
        // new URL() of a bad endpoint throws a TypeError, which is no APIError: 500 without a body.
        report(request, error, "auth.sign-in.social")
        return AuthAnswer().empty(500)
    }
    if (!input.disableRedirect) answer.header("Location", location)
    return answer.json(200, JsonWriter.stringify(jsObject("url" to location, "redirect" to !input.disableRedirect)))
}
