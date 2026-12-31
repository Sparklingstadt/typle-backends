module Typle
  # The paths under /api/auth that typle-r's Better Auth answers (the authPaths plugin of src/server/authPaths.ts), and the
  # length of its cookie cache (server/internal/auth/paths.go). Every other /api/auth path answers 404 notFound.
  module AuthPaths
    BASE = "/api/auth".freeze
    LOCAL_LOGIN = "/sign-in/local".freeze
    DEMO_LOGIN = "/sign-in/demo".freeze

    # Each path the logins use, by its method, as ALLOWED of src/server/authPaths.ts.
    ALLOWED = Set["GET /get-session", "POST /sign-out", "POST /sign-in/social", "GET /callback/github"].freeze

    # EMAIL_LOGIN of src/server/authPaths.ts: the paths of the email login, answered only when it is on.
    EMAIL_LOGIN = Set["POST /sign-up/email", "POST /sign-in/email", "POST /send-verification-email", "POST /confirm-email",
                      "POST /request-password-reset", "POST /reset-password", "POST /change-password"].freeze

    # A whole number of seconds as COOKIE_CACHE_SECONDS may give it: ASCII digits only (no sign, point or space).
    DIGITS = /\A[0-9]+\z/

    module_function

    # Whether method and path (the request's path as it was received, not normalized) are one /api/auth answers:
    # authPathAllowed of src/server/authPaths.ts. The local, demo and email logins are paths only while they are on. HEAD is no
    # GET here: Better Auth's router matches the method exactly.
    def allowed?(method, path, local_login, demo_login, email_login)
      return false unless path.start_with?("#{BASE}/")

      path = path.delete_prefix(BASE)
      return local_login if method == "POST" && path == LOCAL_LOGIN
      return demo_login if method == "POST" && path == DEMO_LOGIN
      return email_login if EMAIL_LOGIN.include?("#{method} #{path}")

      ALLOWED.include?("#{method} #{path}")
    end

    # How long the cookie cache answers without the session row: 300 seconds, which COOKIE_CACHE_SECONDS may only
    # shorten. A value that is not a whole number of seconds from 1 to 300 is ignored (cookieCacheSeconds of
    # src/server/betterAuth.ts).
    def cookie_cache_seconds(value)
      return 300 unless DIGITS.match?(value.to_s)

      seconds = value.to_i
      seconds.between?(1, 300) ? seconds : 300
    end
  end
end
