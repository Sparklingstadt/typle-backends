# GET /api/auth/get-session and POST /api/auth/sign-out (server/internal/web/auth_getsession.go and auth_signout.go).
module Auth
  class SessionsController < BaseController
    # get-session of better-auth/dist/api/routes/session.mjs, with typle-r's settings: the cookie cache on with the
    # compact strategy, no cookieRefreshCache, and disableSessionRefresh, so that a login is never extended. It answers
    # { session, user } or null, always with 200 unless the database fails, and always with Cache-Control: no-store and
    # Pragma: no-cache:
    #
    # - no session_token cookie, or one whose signature does not check out: null;
    # - a session_data cookie that checks out, is of this token and has not ended: its rows, without the database
    #   (unless the query says disableCookieCache), as Better Auth's schemas give them back (CookieCache.cached_output);
    #   one that does not is removed, and the rows are read;
    # - no row, or one that ended before now: the login cookies are removed (delete_session_cookies) and null is
    #   answered; an ended row is deleted;
    # - a row: its rows are answered and a new session_data is set (not for a browser that was not to remember, which
    #   has the dont_remember cookie, nor with disableRefresh in the query), through the session store, which removes the
    #   cache's chunks the request carries (set_cookie_cache).
    #
    # A failure of the database is the APIError FAILED_TO_GET_SESSION (500), with the cookies set before it. The demo
    # account is answered like anyone: only the routes of the account's data refuse it without DEMO_LOGIN.
    def show
      response.headers["Cache-Control"] = "no-store"
      response.headers["Pragma"] = "no-cache"
      return unless auth_ready?

      settings = login_settings
      token = signed_cookie(settings.cookie_name)
      return answer_auth(200, "null") if token.nil?

      begin
        answer_auth(200, session_of(token, settings, Time.now))
      rescue StandardError => e
        Typle::Report.failure(request, e, "auth.get-session")
        raise Typle::ApiError.new(500, "Failed to get session", "FAILED_TO_GET_SESSION")
      end
    end

    # sign-out of better-auth/dist/api/routes/sign-out.mjs and the sign-out hook of sidRelogin in src/server/sidLogin.ts:
    # the body is read and checked (auth_post: the body, the origin, body.callbackURL; then signOutBodySchema), the row
    # of the session_token cookie is deleted (a database that fails is recorded and the sign-out goes on), and the login
    # cookies are removed. typle-r's providers have no RP-initiated logout (disableProviderLogout), so the answer is
    # {"success":true}, and the relogin cookie is left so that the next Sparklingstadt ID login asks for the password.
    def destroy
      return unless auth_ready?

      validate_sign_out_body(auth_post)
      token = signed_cookie(login_settings.cookie_name)
      if token && Typle::DatabaseUrl.configured?
        begin
          AuthSession.delete_token(token)
        rescue StandardError => e
          Typle::Report.failure(request, e, "auth.sign-out")
        end
      end
      delete_session_cookies
      set_auth_cookie(Typle::AuthCookies.relogin_set_cookie(login_settings.secure))
      answer_auth(200, '{"success":true}')
    end

    private

    # The answer of get-session for a signed session token (the body of the try of getSession).
    def session_of(token, settings, now)
      _, data_cookie, dont_cookie = login_cookies
      data = request_cookie(data_cookie.name)
      if !data.to_s.empty? && !query_flag?("disableCookieCache")
        cached = Typle::CookieCache.decode(data, settings.secret, now)
        return Typle::CookieCache.cached_output(cached, now) if cached && cached.session.token == token

        expire_auth_cookie(data_cookie)
      end

      raise "no database to read the session from" unless Typle::DatabaseUrl.configured?

      session, user = AuthSession.find_with_user(token)
      if session.nil? || session.expires_at < now
        delete_session_cookies
        AuthSession.delete_token(session.token) if session
        return "null"
      end

      payload = Typle::CookieCache::Payload.new(session: session, user: user)
      body = Typle::CookieCache.output(payload)
      if signed_cookie(dont_cookie.name).nil? && !query_flag?("disableRefresh")
        set_cookie_cache(data_cookie, Typle::CookieCache.encode(payload, settings.secret, settings.cookie_cache_seconds, now))
      end
      body
    end

    # signOutBodySchema of better-auth/dist/api/routes/sign-out.mjs: an optional object whose callbackURL and state are
    # strings and disableRedirect a boolean. Raises the 400 of a body that fails it.
    def validate_sign_out_body(body)
      issues = Typle::AuthValidation.new
      if issues.expect_object(body, optional: true) && body.defined?
        fields = body.object
        issues.expect(fields, "callbackURL", "string")
        issues.expect(fields, "disableRedirect", "boolean")
        issues.expect(fields, "state", "string")
      end
      issues.check!
    end
  end
end
