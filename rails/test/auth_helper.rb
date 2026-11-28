# What the tests of /api/auth share (the harness of server/internal/web/auth_getsession_test.go): the settings of the
# login, requests sent to the whole app as Rack::MockRequest sends them (no cookie jar, so a request carries exactly the
# headers it is given, and no Cookie header unless one is given), the session rows of a fake database, and the
# failures reported.
module AuthHelper
  SECRET = "test secret"
  BASE = "http://localhost:3000"
  # The clock of the tests of /api/auth (authNow).
  AUTH_NOW = Time.utc(2026, 11, 28, 12)
  TOKEN_COOKIE = "better-auth.session_token"
  DATA_COOKIE = "better-auth.session_data"
  DONT_COOKIE = "better-auth.dont_remember"
  ENV_KEYS = %w[
    TYPLE_BACKEND_COMPARE AUTH_URL BETTER_AUTH_SECRET DEMO_LOGIN COOKIE_CACHE_SECONDS NODE_ENV LOCAL_DEVELOPMENT_LOGIN CRON_SECRET
    AUTH_GITHUB_ID AUTH_GITHUB_SECRET AUTH_SID_ISSUER AUTH_SID_ID AUTH_SID_SECRET
  ].freeze

  # The answer of a request: its status, headers and body, with its Set-Cookie values in their order.
  Answer = Struct.new(:status, :headers, :body) do
    def set_cookies(name = nil)
      values = Array(headers["set-cookie"]).flat_map { |value| value.split("\n") }
      name ? values.select { |value| value.start_with?("#{name}=") } : values
    end
  end

  # A database of session rows, as AuthSession.find_with_user and AuthSession.delete_token answer them (rowStore).
  class FakeRows
    attr_accessor :sessions, :find_error, :delete_error
    attr_reader :deleted

    def initialize(sessions = {})
      @sessions = sessions
      @deleted = []
    end

    def find(token)
      raise find_error if find_error

      sessions[token]
    end

    def delete(token)
      raise delete_error if delete_error

      deleted << token
      sessions.delete(token)
      nil
    end
  end

  # A database of users and the sessions made for them, as the logins' calls answer them (userStore of
  # auth_login_test.go), besides the session rows of FakeRows.
  class FakeUsers < FakeRows
    attr_accessor :find_user_error, :create_user_error, :create_error, :racing
    attr_reader :users, :made, :creates

    def initialize
      super({})
      @users = {}
      @made = []
      @creates = 0
    end

    def find_user(id)
      raise find_user_error if find_user_error

      users[id]
    end

    def create_user(row)
      @creates += 1
      raise create_user_error if create_user_error

      row = row.dup.tap { |made| made.created_at = made.updated_at = AUTH_NOW }
      users[row.id] = row
      # Another request's insert came first: this one breaks the user's unique key.
      raise ActiveRecord::RecordNotUnique, "duplicate key value violates unique constraint" if racing

      row
    end

    def create_session(user_id, expires_at, ip_address, user_agent)
      raise create_error if create_error

      row = Typle::CookieCache::SessionRow.new(
        id: "id#{made.size}", token: "token#{made.size}", user_id: user_id, expires_at: expires_at, created_at: AUTH_NOW,
        updated_at: AUTH_NOW, ip_address: ip_address, user_agent: user_agent,
      )
      made << row
      sessions[row.token] = [row, users[user_id]]
      row
    end
  end

  def self.included(base)
    base.setup do
      @saved_auth_env = ENV_KEYS.to_h { |key| [key, ENV[key]] }
      ENV_KEYS.each { |key| ENV.delete(key) }
      ENV.update("TYPLE_BACKEND_COMPARE" => "1", "AUTH_URL" => BASE, "BETTER_AUTH_SECRET" => SECRET)
      @reports = []
      Typle::RateLimit::LIMITER.clear
      Typle::Oidc.clear_discoveries
    end
    base.teardown do
      @saved_auth_env.each { |key, value| value.nil? ? ENV.delete(key) : ENV[key] = value }
    end
  end

  # A store with one session of a user named Alice, which ends expires seconds after AUTH_NOW (rowsOf).
  def rows_of(token, expires)
    session = Typle::CookieCache::SessionRow.new(
      id: "session-id", token: token, user_id: "github:1", expires_at: AUTH_NOW + expires,
      created_at: AUTH_NOW - 3600, updated_at: AUTH_NOW - 3600, ip_address: "", user_agent: "Mozilla/5.0",
    )
    user = Typle::CookieCache::UserRow.new(
      id: "github:1", name: "Alice", email: "github:1@users.invalid", email_verified: true, image: nil,
      created_at: AUTH_NOW - 86_400, updated_at: AUTH_NOW - 86_400,
    )
    FakeRows.new(token => [session, user])
  end

  # Runs the block at AUTH_NOW with rows as the database, the failures reported collected in @reports.
  def with_rows(rows, now: AUTH_NOW, &block)
    travel_to(now, with_usec: true) do
      Typle::DatabaseUrl.stub(:configured?, true) do
        AuthSession.stub(:find_with_user, ->(token) { rows.find(token) }) do
          AuthSession.stub(:delete_token, ->(token) { rows.delete(token) }) do
            Typle::Report.stub(:failure, ->(_, _, operation) { @reports << operation }, &block)
          end
        end
      end
    end
  end

  # Runs the block as with_rows does, with users as the database of users and sessions too, and created as what the
  # demo login calls when it makes the demo user (Typle::DemoReset.created, which writes the sample to the database).
  def with_users(users, now: AUTH_NOW, created: nil, &block)
    with_rows(users, now: now) do
      AuthUser.stub(:find_row, ->(id) { users.find_user(id) }) do
        AuthUser.stub(:create_row, ->(row) { users.create_user(row) }) do
          AuthSession.stub(:create_for, ->(*args) { users.create_session(*args) }) do
            Typle::DemoReset.stub(:created, created || -> {}, &block)
          end
        end
      end
    end
  end

  # A request to /api/auth/<path> with these cookies; a POST comes from the app's own origin unless headers say
  # otherwise. headers are named as HTTP names them; a nil value leaves the header out.
  def auth_request(method, path, **options) = api_request(method, "/api/auth/#{path}", **options)

  # A request to path (/api/...), as auth_request sends it.
  def api_request(method, path, cookies: nil, headers: {}, body: nil, base: BASE)
    env = {}
    env["HTTP_ORIGIN"] = base if method == "POST"
    env["HTTP_COOKIE"] = cookies.map { |name, value| "#{name}=#{value}" }.join("; ") if cookies
    headers.each do |name, value|
      key = name.casecmp?("Content-Type") ? "CONTENT_TYPE" : "HTTP_#{name.upcase.tr("-", "_")}"
      value.nil? ? env.delete(key) : env[key] = value
    end
    env[:input] = body.is_a?(String) || body.nil? ? body.to_s.b : body
    response = Rack::MockRequest.new(Rails.application).request(method, "#{base}#{path}", env)
    Answer.new(response.status, response.headers, response.body)
  end

  def signed_token(token) = { TOKEN_COOKIE => Typle::Sessions.sign(token, SECRET) }

  def expect_removed(answer, name)
    found = answer.set_cookies(name)
    assert found.last&.start_with?("#{name}=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"),
           "Set-Cookie #{name} = #{found.inspect} (all: #{answer.set_cookies.inspect})"
  end
end
