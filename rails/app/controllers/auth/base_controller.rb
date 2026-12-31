# What the /api/auth paths share (server/internal/web/web.go, New; auth_body.go; auth_getsession.go; auth_signout.go;
# auth_login.go): each request is counted by Better Auth's rate limit (in production), then checked against the paths
# typle-r's authPaths plugin allows (Typle::AuthPaths.allowed?, with the request's path as it was received), and any
# other is a 404 notFound as refuse of src/server/response.ts answers it.
# Better Auth's own answers are not ApplicationController's reply: JSON.stringify's bytes without a newline, as
# better-call writes them, with the Set-Cookie values the endpoint set, in their order.
#
# The endpoints answer through this controller's helpers, in Better Auth's order for a POST: the body (auth_body, as
# better-call's getBody), originCheckMiddleware (validate_origin! then check_redirects!; auth_post does all three), the
# plugins' before hooks, the endpoint's body schema (Typle::AuthValidation), its own middleware (formCsrfMiddleware:
# validate_origin!(force: true)), the endpoint. Cookies are set with set_auth_cookie and removed with expire_auth_cookie
# (expireCookie), and the answer is written with answer_auth. A Typle::ApiError raised on the way is Better Auth's
# APIError: its { message, code } with the cookies set so far. Any other failure is a 500 without a body or cookies
# (better-call's router), not ApplicationController's 503; one that should be recorded under its own name is reported
# and raised as Bodiless.
module Auth
  class BaseController < ApplicationController
    # A failure already reported: the 500 without a body or cookies, reported no more.
    class Bodiless < StandardError; end

    # What is read of a body: far more than any login sends. A longer body is answered as a body that cannot be read.
    BODY_LIMIT = 1 << 20

    # The rate limit comes first, as onRequest runs it before the plugins' (authPaths') own.
    before_action :rate_limit
    before_action :require_allowed_path

    rescue_from StandardError do |error|
      Typle::Report.failure(request, error, "auth.#{controller_name}.#{action_name}") unless error.is_a?(Bodiless)
      response.headers.delete("Set-Cookie")
      head 500
    end

    rescue_from Typle::ApiError do |error|
      answer_auth(error.status, error.body)
    end

    # Every /api/auth path that no route of an allowed one takes: the paths authPaths refuses, and the allowed paths by
    # another method. An allowed path whose handler is not written yet is refused the same way.
    def not_found
      refuse(404, "notFound")
    end

    private

    TOO_MANY_REQUESTS = '{"message":"Too many requests. Please try again later."}'.freeze

    # onRequestRateLimit of better-auth/dist/api/rate-limiter/index.mjs, which runs on every /api/auth/ request before
    # anything else does (auth_login.go, rateLimit), refused paths and /api/auth/ itself too. It is on only when NODE_ENV
    # is production (rateLimit.enabled's default). A request over its limit is answered 429 with Better Auth's body and
    # X-Retry-After.
    def rate_limit
      path = received_path
      return unless login_settings.node_env == "production" && path.start_with?("#{Typle::AuthPaths::BASE}/")

      ip = Typle::RateLimit.client_ip(Typle::Js.header(request.headers["X-Forwarded-For"]))
      allowed, retry_after = Typle::RateLimit::LIMITER.allow(Typle::RateLimit.normalize_path(path), ip)
      return if allowed

      response.headers["X-Retry-After"] = retry_after.to_s
      answer_auth(429, TOO_MANY_REQUESTS)
    end

    def require_allowed_path
      settings = login_settings
      return if Typle::AuthPaths.allowed?(request.request_method, received_path, settings.local_login, settings.demo_login, !settings.mailer.nil?)

      not_found
    end

    # The request's path as it was received: Rails's router takes trailing slashes and repeated slashes off
    # request.path (so /api/auth/get-session/ would be routed as get-session), but Better Auth matches the path as the
    # URL has it.
    def received_path = request.original_fullpath.split("?", 2).first

    # Whether Better Auth could have started: it needs BETTER_AUTH_SECRET and AUTH_URL, or importing
    # src/server/betterAuth.ts throws (authReady). When not, the request is answered with a 500 without a body.
    def auth_ready?
      settings = login_settings
      return true if settings.ready? && !settings.secret.empty?

      Typle::Report.failure(request, RuntimeError.new("BETTER_AUTH_SECRET or AUTH_URL is not set"), "auth.start")
      head 500
      false
    end

    # The Set-Cookie values the endpoint has set, in their order (ctx's response headers).
    def auth_set_cookies = @auth_set_cookies ||= []

    def set_auth_cookie(value) = auth_set_cookies << value

    # Drops what an earlier call set for the cookie named name or for its chunks (name.0, name.1, ...), as
    # removeSetCookieEntries of better-auth/dist/cookies/index.mjs does.
    def remove_auth_cookie(name)
      auth_set_cookies.reject! { |value| value.start_with?("#{name}=", "#{name}.") }
    end

    # expireCookie: what was set for the cookie is dropped, and its removal (empty, Max-Age=0) is set.
    def expire_auth_cookie(cookie)
      remove_auth_cookie(cookie.name)
      set_auth_cookie(Typle::AuthCookies.expire(cookie))
    end

    # Better Auth's session_token, session_data and dont_remember cookies for the settings.
    def login_cookies = Typle::AuthCookies.cookies(login_settings.secure, login_settings.cookie_cache_seconds)

    # deleteSessionCookie of better-auth/dist/cookies/index.mjs: session_token and session_data removed, then each
    # session_data cookie the request carries once more (sessionStore.clean(): the cookie and its chunks), then
    # dont_remember.
    def delete_session_cookies
      token_cookie, data_cookie, dont_cookie = login_cookies
      expire_auth_cookie(token_cookie)
      expire_auth_cookie(data_cookie)
      request_cookie_chunks(data_cookie.name).each { |name| set_auth_cookie(Typle::AuthCookies.expire(data_cookie.dup.tap { |chunk| chunk.name = name })) }
      expire_auth_cookie(dont_cookie)
    end

    # The names of the request's cookies that are the cookie named name or one of its chunks (name.0, name.1, ...), in
    # the order the Cookie header first has them (readExistingChunks of better-auth/dist/cookies/session-store.mjs, with
    # parseCookies of cookie-utils.mjs).
    def request_cookie_chunks(name)
      Typle::Js.header(request.headers["Cookie"].to_s).split(";").filter_map do |part|
        at = part.index("=") or next
        key = part[0, at].gsub(/\A[ \t]+|[ \t]+\z/, "")
        value = part[(at + 1)..].gsub(/\A[ \t]+|[ \t]+\z/, "")
        value = value[1..-2] if value.length >= 2 && value.start_with?('"') && value.end_with?('"')
        next unless COOKIE_NAME.match?(key) && COOKIE_VALUE.match?(value)

        key if key == name || chunk_of?(key, name)
      end.uniq
    end

    # cookieNameRegex and cookieValueRegex of better-auth/dist/cookies/cookie-utils.mjs.
    COOKIE_NAME = /\A[\x21\x23-\x27\x2A\x2B\x2D\x2E\x30-\x39\x41-\x5A\x5E\x5F\x60\x61-\x7A\x7C\x7E]+\z/
    COOKIE_VALUE = /\A[\x20\x21\x23-\x3A\x3C-\x5B\x5D-\x7E]*\z/

    # parseCookieChunkIndex: name.<n> with n a non-negative safe integer written as String(n) writes it.
    def chunk_of?(key, name)
      suffix = key.delete_prefix("#{name}.")
      suffix != key && suffix.match?(/\A(?:0|[1-9][0-9]{0,15})\z/) && suffix.to_i <= Typle::Js::MAX_SAFE
    end

    # The token of a signed cookie of the request (ctx.getSignedCookie): nil when the cookie is not there or its
    # signature does not check out.
    def signed_cookie(name)
      value = Typle::Sessions.cookie_value(request.headers["Cookie"], name)
      value && Typle::Sessions.token(value, login_settings.secret)
    end

    # The value of a cookie of the request (ctx.getCookie, not URL-decoded), or nil.
    def request_cookie(name) = Typle::Sessions.cookie_value(request.headers["Cookie"], name)

    # A z.coerce.boolean() query value, as getSessionQuerySchema reads disableCookieCache and disableRefresh: true for any
    # text but the empty one (so "false" is true), the last of a repeated name read.
    def query_flag?(name)
      value = Typle::AuthBody.query_value(request.query_string, name)
      value = value.last if value.is_a?(Array)
      !value.nil? && !value.empty?
    end

    # Writes the answer: status, the JSON body as it is (no newline), Content-Type application/json, and the cookies set.
    def answer_auth(status, body)
      response.headers["Set-Cookie"] = auth_set_cookies.dup unless auth_set_cookies.empty?
      self.status = status
      self.response_body = body
      response.headers["Content-Type"] = "application/json"
    end

    # The body of the POST, read once (Typle::AuthBody.read). A body that cannot be read (past BODY_LIMIT, or a broken
    # stream) is no APIError: it is reported as auth.body and answered with a 500 without a body.
    def auth_body
      @auth_body ||= begin
        data = read_body
        Typle::AuthBody.read(Typle::Js.header(request.get_header(Typle::BackendGate::CONTENT_TYPE)), data, form: @takes_form || false)
      end
    end

    def read_body
      data = request.body&.read(BODY_LIMIT + 1).to_s
      raise IOError, "the request body is too large" if data.bytesize > BODY_LIMIT

      data
    rescue StandardError => e
      Typle::Report.failure(request, e, "auth.body")
      raise Bodiless
    end

    # The body of an /api/auth POST through originCheckMiddleware, as Better Auth's router runs it before any endpoint:
    # the body, the origin, then the redirects in the body (or the query).
    def auth_post
      body = auth_body
      validate_origin!
      check_redirects!(body)
      body
    end

    # validateOrigin of better-auth/dist/api/middlewares/origin-check.mjs, with AUTH_URL's origin as the only trusted
    # origin. A request without a Cookie header is not checked (it has no login to ride on) unless force (validateFormCsrf
    # asks so of a request that a browser's fetch metadata or Origin says came from a page); one with it must come from
    # the trusted origin, read from Origin, or from Referer when Origin is empty or missing. A "null" Origin of a
    # same-origin page (Sec-Fetch-Site) stands for the request's own origin (getBaseURL without a configured base: the
    # request's URL, its scheme and Host header). Raises the APIError of a refused origin.
    def validate_origin!(force: false)
      return unless force || request.headers.key?("Cookie")

      origin = Typle::Js.header(request.headers["Origin"]).to_s
      candidate = origin.empty? ? Typle::Js.header(request.headers["Referer"]).to_s : origin
      if origin == "null" && Typle::Js.header(request.headers["Sec-Fetch-Site"]) == "same-origin"
        host = request.get_header("HTTP_HOST") || "#{request.get_header("SERVER_NAME")}:#{request.get_header("SERVER_PORT")}"
        candidate = Typle::AuthOrigin.of("#{request.ssl? ? "https" : "http"}://#{host}").to_s
      end
      raise Typle::ApiError.new(403, "Missing or null Origin", "MISSING_OR_NULL_ORIGIN") if candidate.empty? || candidate == "null"

      found = Typle::AuthOrigin.of(candidate)
      raise Typle::ApiError.new(403, "Invalid origin", "INVALID_ORIGIN") if found.nil? || found != login_settings.origin
    end

    # formCsrfMiddleware (validateFormCsrf of better-auth/dist/api/middlewares/origin-check.mjs), which guards the logins
    # that need no session to ride on (auth_login.go, formCsrf):
    #
    # - with a Cookie header, the origin is checked as for any write (validate_origin!);
    # - with Sec-Fetch-Site, -Mode or -Dest (one that is not blank), a cross-site navigation is refused with 403, and any
    #   other request has its origin checked even without a cookie;
    # - with only an Origin or a Referer, the origin is checked;
    # - with none of them (a script that is no browser) it goes through.
    #
    # Raises the APIError of a refused request.
    def form_csrf!
      return validate_origin! if request.headers.key?("Cookie")

      site, mode, dest = %w[Sec-Fetch-Site Sec-Fetch-Mode Sec-Fetch-Dest].map { |name| Typle::Js.header(request.headers[name]) }
      if [site, mode, dest].any? { |value| value && !Typle::Js.trim(value).empty? }
        if site == "cross-site" && mode == "navigate"
          raise Typle::ApiError.new(403, "Cross-site navigation login blocked. This request appears to be a CSRF attack.",
                                    "CROSS_SITE_NAVIGATION_LOGIN_BLOCKED")
        end
        return validate_origin!(force: true)
      end
      validate_origin!(force: true) if Typle::Js.header(request.headers["Origin"]).present? || Typle::Js.header(request.headers["Referer"]).present?
    end

    # The ipAddress a new session records (createSession of the internal adapter, with getIP): the client address
    # X-Forwarded-For gives (Typle::RateLimit.client_ip), else 127.0.0.1 in development and test, else "" (auth_login.go,
    # sessionAddress).
    def session_address
      ip = Typle::RateLimit.client_ip(Typle::Js.header(request.headers["X-Forwarded-For"]))
      return ip if ip
      return "127.0.0.1" if %w[dev development test].include?(login_settings.node_env)

      ""
    end

    # The user agent a new session records: the header, or "" without one.
    def session_user_agent = Typle::Js.header(request.headers["User-Agent"]).to_s

    # setSessionCookie of better-auth/dist/cookies/index.mjs for a session that was just made and its user
    # (auth_login.go, setSessionCookies): the signed token, lasting as a login does unless the browser was not to
    # remember (a dont_remember cookie that checks out), when it ends with the browser and the dont_remember cookie is
    # set again; then the cache of the session and its user (set_cookie_cache), which then has no Max-Age and lasts 60 s. A
    # login that says itself whether the browser is to remember it (rememberMe of sign-in/email) gives remember; a
    # dont_remember cookie of an earlier login is removed when it is.
    def set_session_cookies(session, user, remember: nil)
      settings = login_settings
      token_cookie, data_cookie, dont_cookie = login_cookies
      had = !signed_cookie(dont_cookie.name).nil?
      dont_remember = remember.nil? ? had : !remember
      if dont_remember
        token_cookie = token_cookie.dup.tap { |cookie| cookie.max_age = nil }
        data_cookie = data_cookie.dup.tap { |cookie| cookie.max_age = nil }
      end
      set_auth_cookie(Typle::AuthCookies.set_cookie(token_cookie, Typle::Sessions.sign(session.token, settings.secret)))
      set_auth_cookie(Typle::AuthCookies.set_cookie(dont_cookie, Typle::Sessions.sign("true", settings.secret))) if dont_remember
      expire_auth_cookie(dont_cookie) if had && !dont_remember
      payload = Typle::CookieCache::Payload.new(session: session, user: user)
      set_cookie_cache(data_cookie, Typle::CookieCache.encode(payload, settings.secret, data_cookie.max_age.to_i, Time.now))
    end

    # The session_data cookie set to value as setCookieCache sets it, through the session store (sessionStore.chunk of
    # better-auth/dist/cookies/session-store.mjs): each cookie of the request that is the cache or one of its chunks is
    # removed, in the order the request has them, and the cache itself is set in its place (last when the request had
    # none). The value is never split: typle-r's rows are far below the 4 KB a chunk holds.
    def set_cookie_cache(data_cookie, value)
      cookies = request_cookie_chunks(data_cookie.name).to_h do |name|
        [name, Typle::AuthCookies.expire(data_cookie.dup.tap { |chunk| chunk.name = name })]
      end
      cookies[data_cookie.name] = Typle::AuthCookies.set_cookie(data_cookie, value)
      cookies.each_value { |cookie| set_auth_cookie(cookie) }
    end

    # The redirects originCheckMiddleware checks: the body's member, the label of its error and its code
    # (BASE_ERROR_CODES).
    REDIRECTS = [
      %w[callbackURL callbackURL INVALID_CALLBACK_URL],
      %w[redirectTo redirectURL INVALID_REDIRECT_URL],
      %w[errorCallbackURL errorCallbackURL INVALID_ERROR_CALLBACK_URL],
      %w[newUserCallbackURL newUserCallbackURL INVALID_NEW_USER_CALLBACK_URL],
    ].freeze

    # The rest of originCheckMiddleware: body.callbackURL (or, when that is falsy, the query's callbackURL),
    # body.redirectTo, body.errorCallbackURL and body.newUserCallbackURL, each when truthy, must be a string (400
    # otherwise) that isTrustedOrigin accepts with allowRelativePaths (403 with its code otherwise), checked in that
    # order. Raises the APIError of the first that fails.
    def check_redirects!(body)
      fields = body.object || {}
      REDIRECTS.each do |field, label, code|
        value = fields[field]
        value = Typle::AuthBody.query_value(request.query_string, "callbackURL") if field == "callbackURL" && !Typle::AuthBody.truthy?(value)
        next unless Typle::AuthBody.truthy?(value)
        raise Typle::ApiError.new(400, "Invalid #{label}: expected a string") unless value.is_a?(String)
        raise Typle::ApiError.new(403, "Invalid #{label}", code) unless Typle::AuthOrigin.trusted_redirect?(value, login_settings.origin)
      end
    end
  end
end
