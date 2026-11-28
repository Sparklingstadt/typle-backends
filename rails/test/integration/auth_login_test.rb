require "test_helper"
require_relative "../auth_helper"

# POST /api/auth/sign-in/local and sign-in/demo as server/internal/web/auth_login_test.go checks them: the logins of
# src/server/localLogin.ts and demoLogin.ts, formCsrfMiddleware and setSessionCookie.
class AuthLoginTest < ActiveSupport::TestCase
  include AuthHelper

  DEMO_ANSWER = '{"user":{"id":"demo:shared","name":"デモアカウント","image":""}}'.freeze
  LOCAL_ANSWER = '{"user":{"id":"github:0","name":"ローカル練習用","image":""}}'.freeze
  INVALID = '{"message":"Invalid origin","code":"INVALID_ORIGIN"}'.freeze
  MISSING = '{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}'.freeze
  CROSS_SITE = '{"message":"Cross-site navigation login blocked. This request appears to be a CSRF attack.",' \
               '"code":"CROSS_SITE_NAVIGATION_LOGIN_BLOCKED"}'.freeze

  setup do
    ENV.update("LOCAL_DEVELOPMENT_LOGIN" => "1", "DEMO_LOGIN" => "1")
  end

  def login(path, users, **options)
    with_users(users) { auth_request("POST", path, **options) }
  end

  # The value part of the one Set-Cookie of answer named name (up to its first ";").
  def cookie_of(answer, name)
    found = answer.set_cookies(name)
    assert_equal 1, found.size, "Set-Cookie #{name} = #{found.inspect} (all: #{answer.set_cookies.inspect})"
    found.first.delete_prefix("#{name}=").split(";").first.to_s
  end

  # What both logins answer: the user, the signed token cookie of the session made, and the cache.
  def expect_logged_in(answer, users, body)
    assert_equal [200, body, "application/json"], [answer.status, answer.body, answer.headers["content-type"]]
    assert_equal 1, users.made.size
    row = users.made.first
    assert_equal ["#{TOKEN_COOKIE}=#{Typle::Sessions.sign(row.token, SECRET)}; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax"],
                 answer.set_cookies(TOKEN_COOKIE)
    cached = answer.set_cookies(DATA_COOKIE)
    assert_equal 1, cached.size
    assert_includes cached.first, "; Max-Age=300; Path=/; HttpOnly; SameSite=Lax"
    payload = Typle::CookieCache.decode(cookie_of(answer, DATA_COOKIE), SECRET, AUTH_NOW)
    assert_equal [row.token, row.user_id, Typle::CookieCache.millis(AUTH_NOW)], [payload.session.token, payload.user.id, payload.updated_at]
    assert_empty answer.set_cookies(DONT_COOKIE)
    # The token, then the cache, as setSessionCookie sets them.
    assert_equal [TOKEN_COOKIE, DATA_COOKIE], answer.set_cookies.map { |value| value.split("=").first }
  end

  test "the logins refuse what formCsrfMiddleware refuses" do
    cases = {
      "cross-site navigation" => [{ "Sec-Fetch-Site" => "cross-site", "Sec-Fetch-Mode" => "navigate" }, nil, CROSS_SITE],
      # Fetch metadata of a cross-site fetch that is not a navigation: the origin is looked at, which is not ours.
      "cross-site fetch" => [{ "Sec-Fetch-Site" => "cross-site", "Sec-Fetch-Mode" => "cors", "Origin" => "https://evil.example" }, nil, INVALID],
      "fetch metadata without an origin" => [{ "Origin" => nil, "Sec-Fetch-Mode" => "cors" }, nil, MISSING],
      "only Sec-Fetch-Dest" => [{ "Origin" => nil, "Sec-Fetch-Dest" => "empty" }, nil, MISSING],
      "another origin" => [{ "Origin" => "https://evil.example" }, nil, INVALID],
      "another referer" => [{ "Origin" => nil, "Referer" => "https://evil.example/x" }, nil, INVALID],
      "a cookie and another origin" => [{ "Origin" => "https://evil.example" }, { "x" => "y" }, INVALID],
      "a cookie and no origin" => [{ "Origin" => nil }, { "x" => "y" }, MISSING],
    }
    %w[sign-in/local sign-in/demo].each do |path|
      cases.each do |name, (headers, cookies, body)|
        users = FakeUsers.new
        answer = login(path, users, headers: headers, cookies: cookies)
        assert_equal [403, body], [answer.status, answer.body], "#{path} #{name}"
        assert_empty users.made, "#{path} #{name}"
        assert_empty users.users, "#{path} #{name}"
        assert_empty answer.set_cookies, "#{path} #{name}"
      end
    end
  end

  # A request with nothing to judge it by (curl) goes through, as validateFormCsrf lets it; so does a same-site
  # navigation, and a fetch whose metadata says cross-site but whose origin is the app's.
  test "the logins answer requests without browser headers" do
    [
      { "Origin" => nil },
      { "Sec-Fetch-Site" => "same-origin", "Sec-Fetch-Mode" => "navigate" },
      { "Sec-Fetch-Site" => "cross-site", "Sec-Fetch-Mode" => "cors" },
      # Blank fetch metadata is none.
      { "Origin" => nil, "Sec-Fetch-Site" => " ", "Sec-Fetch-Mode" => "" },
    ].each do |headers|
      answer = login("sign-in/demo", FakeUsers.new, headers: headers)
      assert_equal 200, answer.status, "#{headers}: #{answer.body}"
    end
  end

  test "the logins keep to the settings" do
    # Off: authPaths answers 404 before the endpoint.
    with_env("LOCAL_DEVELOPMENT_LOGIN" => nil, "DEMO_LOGIN" => nil) do
      %w[sign-in/local sign-in/demo].each do |path|
        answer = login(path, FakeUsers.new)
        assert_equal [404, "{\"error\":\"notFound\"}\n"], [answer.status, answer.body], path
      end
    end
    # The local login only at a plain http AUTH_URL of this machine.
    with_env("AUTH_URL" => "https://typle.example") do
      assert_equal 404, login("sign-in/local", FakeUsers.new, base: "https://typle.example").status
    end
    # Without the secret Better Auth does not start.
    with_env("BETTER_AUTH_SECRET" => nil) do
      answer = login("sign-in/demo", FakeUsers.new)
      assert_equal [500, ""], [answer.status, answer.body]
    end
    # GET is no login.
    answer = with_users(FakeUsers.new) { auth_request("GET", "sign-in/demo") }
    assert_equal [404, "{\"error\":\"notFound\"}\n"], [answer.status, answer.body]
  end

  test "the local login signs in as github:0" do
    users = FakeUsers.new
    answer = login("sign-in/local", users, headers: { "User-Agent" => "Mozilla/5.0", "X-Forwarded-For" => "203.0.113.9" })
    expect_logged_in(answer, users, LOCAL_ANSWER)
    user = users.users["github:0"]
    assert_equal ["ローカル練習用", "github:0@users.invalid", true, ""], [user.name, user.email, user.email_verified, user.image]
    assert_equal AUTH_NOW + (30 * 24 * 3600), users.made.first.expires_at
    assert_equal ["203.0.113.9", "Mozilla/5.0"], [users.made.first.ip_address, users.made.first.user_agent]
    # The second login finds the user. Without an address it records none (outside development and test).
    login("sign-in/local", users)
    assert_equal [1, 2, "", ""], [users.creates, users.made.size, users.made[1].ip_address, users.made[1].user_agent]
    # In development and test getIP falls back to 127.0.0.1.
    %w[development dev test].each do |env|
      with_env("NODE_ENV" => env) { login("sign-in/local", users) }
      assert_equal "127.0.0.1", users.made.last.ip_address, env
    end
  end

  test "the demo login makes the user once and a two-day session" do
    users = FakeUsers.new
    created = 0
    made = lambda do
      created += 1
      assert users.users.key?("demo:shared"), "the demo's sample was written before the user was made"
    end
    Typle::DemoReset.stub(:created, made) do
      login("sign-in/demo", users)
      assert_equal [1, 1], [created, users.creates]
      user = users.users["demo:shared"]
      assert_equal ["demo:shared@users.invalid", true, "デモアカウント"], [user.email, user.email_verified, user.name]
      assert_equal AUTH_NOW + (48 * 3600), users.made.first.expires_at
      login("sign-in/demo", users)
      assert_equal [1, 1, 2], [created, users.creates, users.made.size]
    end
  end

  test "the demo login answers the user" do
    users = FakeUsers.new
    Typle::DemoReset.stub(:created, nil) do
      expect_logged_in(login("sign-in/demo", users), users, DEMO_ANSWER)
    end
  end

  # The local login does not write the demo's sample.
  test "the local login has no created hook" do
    Typle::DemoReset.stub(:created, -> { flunk "the local login wrote the demo's sample" }) do
      assert_equal 200, login("sign-in/local", FakeUsers.new).status
    end
  end

  # A browser that was not to remember (dont_remember) gets a cookie of its own session, and the cache with it, as
  # setSessionCookie does.
  test "a login keeps a dont_remember browser" do
    users = FakeUsers.new
    answer = login("sign-in/local", users, cookies: { DONT_COOKIE => Typle::Sessions.sign("true", SECRET) })
    row = users.made.first
    assert_equal ["#{TOKEN_COOKIE}=#{Typle::Sessions.sign(row.token, SECRET)}; Path=/; HttpOnly; SameSite=Lax"], answer.set_cookies(TOKEN_COOKIE)
    assert_equal ["#{DONT_COOKIE}=#{Typle::Sessions.sign("true", SECRET)}; Path=/; HttpOnly; SameSite=Lax"], answer.set_cookies(DONT_COOKIE)
    cached = answer.set_cookies(DATA_COOKIE)
    assert_equal 1, cached.size
    assert_not_includes cached.first, "Max-Age"
    assert_equal [TOKEN_COOKIE, DONT_COOKIE, DATA_COOKIE], answer.set_cookies.map { |value| value.split("=").first }
    # The cache lasts 60 s here, not the 300 of a browser that remembers.
    assert_not_nil Typle::CookieCache.decode(cookie_of(answer, DATA_COOKIE), SECRET, AUTH_NOW + 59)
    assert_nil Typle::CookieCache.decode(cookie_of(answer, DATA_COOKIE), SECRET, AUTH_NOW + 61)
    # A dont_remember cookie that does not check out is none.
    answer = login("sign-in/local", FakeUsers.new, cookies: { DONT_COOKIE => "true.forged" })
    assert_empty answer.set_cookies(DONT_COOKIE)
    assert_includes answer.set_cookies(TOKEN_COOKIE).first, "Max-Age=2592000"
  end

  # setCookieCache writes through the session store, which removes the cache's chunks the request carries
  # (sessionStore.chunk): the cookie itself is set in its place, each chunk is removed.
  test "a login removes the cache's chunks the request carries" do
    cookies = { "#{DATA_COOKIE}.1" => "a", DATA_COOKIE => "old", "#{DATA_COOKIE}.x" => "b", "#{DATA_COOKIE}.0" => "c" }
    answer = login("sign-in/local", FakeUsers.new, cookies: cookies)
    assert_equal 200, answer.status, answer.body
    names = answer.set_cookies.map { |value| value.split("=").first }
    assert_equal [TOKEN_COOKIE, "#{DATA_COOKIE}.1", DATA_COOKIE, "#{DATA_COOKIE}.0"], names
    assert_equal "#{DATA_COOKIE}.1=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", answer.set_cookies[1]
    assert_includes answer.set_cookies[2], "; Max-Age=300; Path=/"
    assert_not_equal "old", cookie_of(answer, DATA_COOKIE)
    assert_equal "#{DATA_COOKIE}.0=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", answer.set_cookies[3]
  end

  test "the logins answer 500 when the database fails" do
    boom = RuntimeError.new("down")
    { "find user" => :find_user_error=, "create user" => :create_user_error=, "create session" => :create_error= }.each do |name, setter|
      users = FakeUsers.new
      users.public_send(setter, boom)
      @reports = []
      answer = Typle::DemoReset.stub(:created, nil) { login("sign-in/demo", users) }
      assert_equal [500, "", []], [answer.status, answer.body, answer.set_cookies], name
      assert_equal ["auth.sign-in.demo"], @reports, name
    end
    # No database at all.
    @reports = []
    answer = Typle::DatabaseUrl.stub(:configured?, false) do
      Typle::Report.stub(:failure, ->(_, _, operation) { @reports << operation }) { auth_request("POST", "sign-in/local") }
    end
    assert_equal [500, ""], [answer.status, answer.body]
    assert_equal ["auth.sign-in.local"], @reports
  end

  # A reset that fails fails the login (Better Auth awaits created()), after the user is made.
  test "the demo login fails when the reset fails" do
    users = FakeUsers.new
    answer = Typle::DemoReset.stub(:created, -> { raise "reset" }) { login("sign-in/demo", users) }
    assert_equal [500, [], ["auth.sign-in.demo"]], [answer.status, users.made, @reports]
    assert users.users.key?("demo:shared")
  end

  # Two first logins at once: the one whose insert loses fails as Better Auth's createUser does (the unique key of the
  # user's id), with a 500 and no sample written. (The Go backend finds the user the other made and answers 200.)
  test "the demo login losing the race to make the user" do
    users = FakeUsers.new
    created = 0
    users.racing = true
    answer = Typle::DemoReset.stub(:created, -> { created += 1 }) { login("sign-in/demo", users) }
    assert_equal [500, 0, 0], [answer.status, created, users.made.size]
    assert_equal ["auth.sign-in.demo"], @reports
  end

  # The logins against the database: the rows they make read back through get-session with the cookie they set.
  test "the local login against the database" do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    existed = AuthUser.exists?(id: "github:0")
    answer = auth_request("POST", "sign-in/local", headers: { "X-Forwarded-For" => "203.0.113.7" })
    assert_equal [200, LOCAL_ANSWER], [answer.status, answer.body]
    token = Typle::Sessions.token(cookie_of(answer, TOKEN_COOKIE), SECRET)
    assert_not_nil token, "the token cookie does not check out"
    row, user = AuthSession.find_with_user(token)
    assert_equal ["github:0", "github:0@users.invalid", true, "ローカル練習用", ""], [user.id, user.email, user.email_verified, user.name, user.image]
    assert_equal "203.0.113.7", row.ip_address
    assert_operator row.expires_at - Time.now, :>, 29 * 24 * 3600
    got = auth_request("GET", "get-session", cookies: { TOKEN_COOKIE => cookie_of(answer, TOKEN_COOKIE) })
    assert_equal 200, got.status
    assert_includes got.body, '"id":"github:0"'
  ensure
    AuthSession.delete_token(token) if token
    AuthUser.where(id: "github:0").delete_all if existed == false
  end
end
