module Typle
  # The login settings as typle-r reads them (server/internal/web/config.go, LoginFromEnv): AUTH_URL as readLoginSettings
  # of src/server/settings.ts (the app's origin), BETTER_AUTH_SECRET as betterAuthSettings of src/server/authUser.ts
  # (trimmed), DEMO_LOGIN as demoConfigured, the local login as localLoginAllowed, the providers as githubConfigured of
  # src/lib/githubLogin.ts and sidConfigured of src/lib/sidLogin.ts, CRON_SECRET for /api/demo/reset,
  # COOKIE_CACHE_SECONDS as cookieCacheSeconds of src/server/betterAuth.ts and NODE_ENV for Better Auth's rate limit.
  class LoginSettings
    # Every variable read, so that the settings can be read once for each set of their values.
    ENV_KEYS = %w[
      AUTH_URL BETTER_AUTH_SECRET DEMO_LOGIN LOCAL_DEVELOPMENT_LOGIN LOCAL_DEVELOPMENT_LAN_HOST VERCEL
      AUTH_GITHUB_ID AUTH_GITHUB_SECRET AUTH_SID_ISSUER AUTH_SID_ID AUTH_SID_SECRET CRON_SECRET COOKIE_CACHE_SECONDS NODE_ENV
    ].freeze

    # The client ID and secret of the GitHub login.
    OAuthClient = Struct.new(:id, :secret)
    # The Sparklingstadt ID login's OpenID Connect settings.
    SidConfig = Struct.new(:issuer, :id, :secret)

    # origin is nil when AUTH_URL is not an http(s) URL with a host (readLoginSettings is null: the routes answer 503
    # authUnavailable; ready? is false). secret may be empty: Better Auth then fails to start, which the routes that need
    # the login answer with 503 databaseUnavailable. local_login is whether the made-up login for development on this
    # machine is on; github and sid are nil unless every one of their variables is set; cookie_cache_seconds is
    # COOKIE_CACHE_SECONDS as AuthPaths.cookie_cache_seconds reads it.
    attr_reader :origin, :secure, :secret, :demo_login, :local_login, :github, :sid, :cron_secret, :cookie_cache_seconds, :node_env

    def self.read(env = ENV)
      origin, secure, hostname = origin_of(env["AUTH_URL"].to_s)
      github = OAuthClient.new(env["AUTH_GITHUB_ID"], env["AUTH_GITHUB_SECRET"])
      sid = SidConfig.new(env["AUTH_SID_ISSUER"], env["AUTH_SID_ID"], env["AUTH_SID_SECRET"])
      new(
        origin: origin,
        secure: secure || false,
        secret: Js.trim(env["BETTER_AUTH_SECRET"].to_s),
        demo_login: env["DEMO_LOGIN"] == "1",
        local_login: !origin.nil? && local_login_allowed?(env, secure, hostname),
        github: github.to_a.none? { |value| value.to_s.empty? } ? github : nil,
        sid: sid.to_a.none? { |value| value.to_s.empty? } ? sid : nil,
        cron_secret: env["CRON_SECRET"].to_s,
        cookie_cache_seconds: AuthPaths.cookie_cache_seconds(env["COOKIE_CACHE_SECONDS"]),
        node_env: env["NODE_ENV"].to_s,
      )
    end

    # The origin of an http or https URL as new URL(text).origin gives it, whether it is https, and its host name
    # (without the brackets of an IPv6 address).
    def self.origin_of(text)
      uri = URI.parse(text.gsub(/\A[\x00-\x20]+|[\x00-\x20]+\z/, ""))
      scheme = uri.scheme&.downcase
      host = uri.host&.downcase
      return nil unless %w[http https].include?(scheme) && host.present?

      port = uri.port.nil? || uri.port == uri.default_port ? "" : ":#{uri.port}"
      ["#{scheme}://#{host}#{port}", scheme == "https", uri.hostname.downcase]
    rescue URI::Error
      nil
    end

    # Whether the local login may be on, as localLoginAllowed of src/server/settings.ts with readLoginSettings's VERCEL
    # check (LocalLoginAllowed of server/internal/web/config.go): LOCAL_DEVELOPMENT_LOGIN is 1, this is not Vercel, and
    # AUTH_URL is plain http to this machine (localhost, 127.0.0.1 or [::1]) or to a private IPv4 address that
    # LOCAL_DEVELOPMENT_LAN_HOST names exactly.
    def self.local_login_allowed?(env, secure, hostname)
      return false if secure || env["VERCEL"] == "1" || env["LOCAL_DEVELOPMENT_LOGIN"] != "1"
      return true if %w[localhost 127.0.0.1 ::1].include?(hostname)

      octets = hostname.split(".", -1)
      return false unless octets.size == 4 && octets.all? { |octet| octet.match?(/\A(?:0|[1-9][0-9]{0,2})\z/) && octet.to_i <= 255 }

      n = octets.map(&:to_i)
      private = n[0] == 10 || (n[0] == 172 && n[1].between?(16, 31)) || (n[0] == 192 && n[1] == 168)
      private && env["LOCAL_DEVELOPMENT_LAN_HOST"] == hostname
    end

    def initialize(origin:, secure:, secret:, demo_login:, local_login: false, github: nil, sid: nil, cron_secret: "",
                   cookie_cache_seconds: 300, node_env: "")
      @origin = origin
      @secure = secure
      @secret = secret
      @demo_login = demo_login
      @local_login = local_login
      @github = github
      @sid = sid
      @cron_secret = cron_secret
      @cookie_cache_seconds = cookie_cache_seconds
      @node_env = node_env
    end

    # Whether AUTH_URL gave the app's origin (readLoginSettings is not null).
    def ready? = !origin.nil?

    # The login cookie's name: __Secure- over HTTPS.
    def cookie_name = Sessions.cookie_name(secure)
  end
end
