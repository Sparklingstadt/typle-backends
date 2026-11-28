# What the /api/auth paths share (server/internal/web/web.go, New; auth_body.go; auth_getsession.go; auth_signout.go):
# each request is checked against the paths typle-r's authPaths plugin allows (Typle::AuthPaths.allowed?, with the
# request's path as it was received), and any other is a 404 notFound as refuse of src/server/response.ts answers it.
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

    def require_allowed_path
      settings = login_settings
      return if Typle::AuthPaths.allowed?(request.request_method, request.path, settings.local_login, settings.demo_login)

      not_found
    end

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
        Typle::AuthBody.read(Typle::Js.header(request.get_header(Typle::BackendGate::CONTENT_TYPE)), data)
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
