# POST /api/account/signout-everywhere (answerSignOutEverywhere of src/server/accountApi.ts, with the relogin cookie of
# withSidRelogin of src/server/sidLogin.ts; server/internal/web/signout_everywhere.go): every session of the account is
# deleted and this browser's cookies removed. Other methods are 405 (config/routes.rb).
class AccountsController < ApplicationController
  # The order of answerSignOutEverywhere: 503 without the login settings, 403 from another origin (sameOrigin, not
  # Better Auth's validateOrigin), the session read from its row, 403 for the demo account, the deletion, then 204. The
  # cookies are kept when the sessions cannot be deleted, so that the user can try again. Another device may still read
  # as signed in until its cookie cache (COOKIE_CACHE_SECONDS) runs out.
  def signout_everywhere
    settings = login_settings
    return refuse(503, "authUnavailable") unless settings.ready?
    return refuse(403, "forbiddenRequest") unless Typle::Js.header(request.headers["Origin"]) == settings.origin

    # Not from the cookie cache: a session that was revoked must not end the owner's other logins.
    require_owner(fresh: true)
    return if performed?
    # The demo account is shared: ending its sessions would sign every other visitor out.
    return refuse(403, "demoAccount") if @owner == DEMO_ACCOUNT_ID

    begin
      AuthSession.delete_user_sessions(@owner)
    rescue StandardError => e
      Typle::Report.failure(request, e, "session.revoke")
      return refuse(503, "databaseUnavailable")
    end
    token_cookie, data_cookie, = Typle::AuthCookies.cookies(settings.secure, settings.cookie_cache_seconds)
    response.headers["Cache-Control"] = "private, no-store"
    response.headers["Vary"] = "Cookie"
    response.headers["Set-Cookie"] = [expired(token_cookie), expired(data_cookie), relogin(settings.secure)]
    head 204
  end

  private

  # `expired` of accountApi.ts: a Set-Cookie value that removes the cookie from the browser.
  def expired(cookie)
    "#{cookie.name}=; Path=#{cookie.path}; Max-Age=0#{"; HttpOnly" if cookie.http_only}#{"; Secure" if cookie.secure}; SameSite=Lax"
  end

  # The cookie withSidRelogin leaves after signing out of every device went through, written as it writes it
  # (attributes in its order, Max-Age last), so that the next Sparklingstadt ID login asks for the password.
  def relogin(secure)
    "#{Typle::AuthCookies::RELOGIN}=1; Path=/; HttpOnly; SameSite=Lax#{"; Secure" if secure}; Max-Age=#{Typle::AuthCookies::SESSION_SECONDS}"
  end
end
