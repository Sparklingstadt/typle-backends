require "securerandom"

module Typle
  # The login with an email address and a password (server/internal/auth/email.go): src/lib/emailLogin.ts,
  # src/lib/returnPath.ts and the limits of src/server/limits.ts.
  module EmailLogin
    # ACCOUNT_PREFIX: what the account ID of this login starts with (email:<UUID>).
    PREFIX = "email:".freeze
    PASSWORD_LENGTH = (10..128)
    # How long the link that confirms an address is valid (CONFIRM_SECONDS), and the one that sets a new password.
    CONFIRM_SECONDS = 24 * 60 * 60
    RESET_SECONDS = 30 * 60
    # How long a login lasts, and one made with rememberMe false.
    SESSION_SECONDS = AuthCookies::SESSION_SECONDS
    UNREMEMBERED_SECONDS = 24 * 60 * 60
    HOME = "/home".freeze

    # z.email()'s pattern, which Better Auth holds an address to.
    ZOD_EMAIL = /\A(?:[A-Za-z0-9_'+\-]+\.)*[A-Za-z0-9_'+\-]*[A-Za-z0-9_+-]@(?:[A-Za-z0-9][A-Za-z0-9\-]*\.)+[A-Za-z]{2,}\z/

    # A limit of typle_auth_limits: max hits in window seconds, after which the key is blocked for as long. reserve is how
    # many of max this caller leaves to the others that count on the same key.
    Limit = Struct.new(:key, :max, :window, :reserve)

    module_function

    # isEmailAccount: whether an account is one of this login, the only ones with a password.
    def account?(id) = id.start_with?(PREFIX)

    def new_account_id = "#{PREFIX}#{SecureRandom.uuid}"

    # The cookie that names the account a browser signed up (signupCookie of src/server/emailLogin.ts), as long as the link
    # sent for it is valid.
    def signup_cookie(secure)
      AuthCookies::Cookie.new(name: "#{"__Secure-" if secure}better-auth.signup", path: "/", max_age: CONFIRM_SECONDS, http_only: true,
                              secure: secure, same_site: "Lax")
    end

    # realEmail: the address text stands for, trimmed and lower-cased, or nil when it has no form of an address or is under
    # .invalid.
    def real_email(text)
      email = Js.lower(Js.trim(text))
      local, domain, more = email.split("@", -1)
      name, dot, top = domain.to_s.rpartition(".")
      return nil if local.to_s.empty? || more || dot.empty? || name.empty? || top.empty? || email.match?(/#{Js::SPACE}/o)

      email unless Js.length(email) > 254 || email.end_with?(".invalid")
    end

    def zod_email?(text) = ZOD_EMAIL.match?(text)

    def password_too_long?(password) = Js.length(password) > PASSWORD_LENGTH.max

    # passwordProblem: whether password may not be set as a new one.
    def password_problem?(password)
      !PASSWORD_LENGTH.cover?(Js.length(password)) || [/[A-Za-z]/, /[0-9]/, /[\p{P}\p{S}]/].any? { |kind| !kind.match?(password) }
    end

    # returnPath: value when it is a path of this site, written as new URL writes it, and /home otherwise.
    def return_path(value)
      return HOME if !value.start_with?("/") || value.start_with?("//") || value.match?(/[\u0000-\u001f\u007f\\]/)

      rest, _, fragment = value.sub(/ +\z/, "").partition("#")
      rest, _, query = rest.partition("?")
      segments = []
      parts = rest[1..].split("/", -1)
      parts = [""] if parts.empty?
      parts.each_with_index do |part, i|
        case part.downcase.gsub("%2e", ".")
        when ".."
          segments.pop
          segments << "" if i == parts.size - 1
        when "."
          segments << "" if i == parts.size - 1
        else segments << percent_encode(part, "\"#<>?^`{} ")
        end
      end
      path = "/#{segments.join("/")}"
      return HOME if path.start_with?("//")

      path << "?" << percent_encode(query, "\"#<>' ") unless query.empty?
      path << "#" << percent_encode(fragment, "\"<>` ") unless fragment.empty?
      path
    end

    # Escapes the characters of set and those outside ASCII, as the URL standard's percent-encode sets do.
    def percent_encode(text, set)
      text.each_byte.map { |byte| byte >= 0x7f || set.include?(byte.chr) ? format("%%%02X", byte) : byte.chr }.join
    end

    # LIMITS of src/server/limits.ts.
    def login_fail_email(email) = Limit.new("login-fail:email:#{email}", 5, 15 * 60, 0)
    def login_fail_ip(ip) = Limit.new("login-fail:ip:#{ip}", 30, 15 * 60, 0)
    def signup_ip(ip) = Limit.new("signup:ip:#{ip}", 5, 60 * 60, 0)
    def mail_target(email) = Limit.new("mail:target:#{email}", 3, 60 * 60, 0)
    def mail_ip(ip) = Limit.new("mail:ip:#{ip}", 10, 60 * 60, 0)

    # Every mail the app sends in the UTC day of now. scope (TYPLE_MAIL_CAP_SCOPE) keeps the tests' apart. The weekly reports
    # count on it with a reserve of 30, left for confirming and resetting.
    def mail_daily(scope, now, reserve: 0)
      Limit.new("mail:global:#{"#{scope}:" unless scope.empty?}#{now.getutc.strftime("%Y-%m-%d")}", 80, 24 * 60 * 60, reserve)
    end

    # clientIp of limits.ts: the client of a request as the limits per address know it, read from its X-Forwarded-For (its
    # last value; "unknown" without one). An IPv6 client is known by its /64. It is not RateLimit.client_ip, Better Auth's
    # reading of the same header.
    def limit_ip(forwarded_for)
      last = forwarded_for.to_s.split(",").map { |value| Js.trim(value) }.reject(&:empty?).last
      return "unknown" if last.nil?

      address = last.split("%", 2).first.to_s
      return last unless RateLimit.ipv6?(address)

      groups = RateLimit.ipv6_pieces(address)
      if groups.first(5).all?(0) && groups[5] == 0xffff
        return [groups[6] >> 8, groups[6] & 255, groups[7] >> 8, groups[7] & 255].join(".")
      end
      "#{groups.first(4).map { |group| group.to_s(16) }.join(":")}::/64"
    end
  end
end
