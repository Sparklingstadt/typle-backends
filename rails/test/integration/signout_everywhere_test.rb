require "test_helper"
require_relative "../auth_helper"

# POST /api/account/signout-everywhere as server/internal/web/signout_everywhere_test.go checks it
# (answerSignOutEverywhere of src/server/accountApi.ts with withSidRelogin of src/server/sidLogin.ts).
class SignOutEverywhereTest < ActiveSupport::TestCase
  include AuthHelper

  OWNER = "github:1".freeze
  PATH = "/api/account/signout-everywhere".freeze
  WANT = [
    "better-auth.session_token=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
    "better-auth.session_data=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
    "typle-sid-relogin=1; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000",
  ].freeze

  def token_of(owner) = "session-of:#{owner}"

  # A POST of the app's own origin signed in as owner (nil: no session cookie).
  def sign_out_everywhere(owner, headers: {}, cookies: {}, base: BASE, secure: false)
    cookies = cookies.merge(Typle::Sessions.cookie_name(secure) => Typle::Sessions.sign(token_of(owner), SECRET)) if owner
    api_request("POST", PATH, cookies: cookies.empty? ? nil : cookies, headers: headers, base: base)
  end

  def expect_error(answer, status, key)
    assert_equal [status, "{\"error\":\"#{key}\"}\n"], [answer.status, answer.body]
  end

  # Runs the block with a database said to be there whose sessions are "session-of:<owner>", read from their rows only
  # (@asked collects the tokens read), and whose deletions are collected in @revoked.
  def with_sessions(revoke: ->(owner) { @revoked << owner }, user_of: nil, &block)
    @asked = []
    @revoked = []
    user_of ||= lambda do |token, _now|
      @asked << token
      owner = token.delete_prefix("session-of:")
      owner == token ? nil : Typle::Session.new(owner, "", "")
    end
    Typle::DatabaseUrl.stub(:configured?, true) do
      AuthSession.stub(:user_of, user_of) do
        AuthSession.stub(:delete_user_sessions, revoke) do
          Typle::Report.stub(:failure, ->(_, _, operation) { @reports << operation }, &block)
        end
      end
    end
  end

  test "every session of the account is deleted and this browser's cookies removed" do
    with_sessions do
      answer = sign_out_everywhere(OWNER)
      assert_equal [204, ""], [answer.status, answer.body]
      assert_equal ["private, no-store", "Cookie"], [answer.headers["cache-control"], answer.headers["vary"]]
      assert_equal [OWNER], @revoked
      assert_equal WANT, answer.set_cookies
    end
  end

  test "over HTTPS the cookies are the secure ones" do
    with_env("AUTH_URL" => "https://typle.example") do
      with_sessions do
        answer = sign_out_everywhere(OWNER, base: "https://typle.example", secure: true)
        assert_equal 204, answer.status, answer.body
        assert_equal [
          "__Secure-better-auth.session_token=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
          "__Secure-better-auth.session_data=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
          "typle-sid-relogin=1; Path=/; HttpOnly; SameSite=Lax; Secure; Max-Age=2592000",
        ], answer.set_cookies
      end
    end
  end

  test "the refusals" do
    with_sessions do
      # No login settings.
      with_env("AUTH_URL" => nil) { expect_error(sign_out_everywhere(OWNER), 503, "authUnavailable") }
      # Only POST.
      answer = api_request("GET", PATH, cookies: { TOKEN_COOKIE => Typle::Sessions.sign(token_of(OWNER), SECRET) })
      expect_error(answer, 405, "methodNotAllowed")
      assert_equal "POST", answer.headers["allow"]
      # The app's own Origin, not the Referer, and none at all.
      { "no origin" => { "Origin" => nil }, "only a referer" => { "Origin" => nil, "Referer" => "#{BASE}/settings" },
        "another origin" => { "Origin" => "https://evil.example" }, "the origin written otherwise" => { "Origin" => "HTTP://LOCALHOST:3000" } }.each do |name, headers|
        answer = sign_out_everywhere(OWNER, headers: headers)
        expect_error(answer, 403, "forbiddenRequest")
        assert_empty answer.set_cookies, name
      end
      # No session cookie, or one that checks out but has no row, even with a cookie cache of it: the row is read.
      expect_error(sign_out_everywhere(nil), 401, "loginRequired")
      made = AUTH_NOW
      cached = Typle::CookieCache.encode(Typle::CookieCache::Payload.new(
        session: Typle::CookieCache::SessionRow.new(id: "s1", token: "deleted-token", user_id: OWNER, expires_at: made + 86_400,
                                                    created_at: made, updated_at: made),
        user: Typle::CookieCache::UserRow.new(id: OWNER, name: "Cached", email: "#{OWNER}@users.invalid", email_verified: true,
                                              created_at: made, updated_at: made),
      ), SECRET, 3600, made)
      answer = travel_to(made) do
        api_request("POST", PATH, cookies: { TOKEN_COOKIE => Typle::Sessions.sign("deleted-token", SECRET), DATA_COOKIE => cached })
      end
      expect_error(answer, 401, "loginRequired")
      assert_empty answer.set_cookies
      assert_includes @asked, "deleted-token"
      # The shared demo account stays signed in for the others.
      with_env("DEMO_LOGIN" => "1") { expect_error(sign_out_everywhere("demo:shared"), 403, "demoAccount") }
      # And without DEMO_LOGIN its session is none.
      expect_error(sign_out_everywhere("demo:shared"), 401, "loginRequired")
      assert_empty @revoked
    end
  end

  # A database that cannot delete keeps the cookies, so that the user can try again; the failure is recorded.
  test "when the database fails" do
    with_sessions(revoke: ->(_) { raise ActiveRecord::ConnectionNotEstablished, "down" }) do
      answer = sign_out_everywhere(OWNER)
      expect_error(answer, 503, "databaseUnavailable")
      assert_empty answer.set_cookies
      assert_equal ["session.revoke"], @reports
    end
    # A session that cannot be read.
    @reports = []
    with_sessions(user_of: ->(*) { raise ActiveRecord::ConnectionNotEstablished, "down" }) do
      expect_error(sign_out_everywhere(OWNER), 503, "databaseUnavailable")
      assert_equal ["session.check"], @reports
    end
  end

  test "against the database every row of the account goes" do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    owners = Array.new(2) { "rails-test:#{SecureRandom.hex(8)}" }
    owners.each do |owner|
      AuthUser.insert_all([{ id: owner, name: "Test", email: "#{owner}@users.invalid", email_verified: true }], record_timestamps: false)
      AuthSession.insert_all([{ id: owner, token: token_of(owner), user_id: owner, expires_at: 1.day.from_now }], record_timestamps: false)
    end
    owner, bystander = owners
    # A second device's session of the same account, and another account's, which stays.
    other = AuthSession.create_for(owner, Time.now + 3600, "", "")
    answer = sign_out_everywhere(owner)
    assert_equal [204, ""], [answer.status, answer.body]
    assert_equal WANT, answer.set_cookies
    assert_nil AuthSession.find_with_user(token_of(owner))
    assert_nil AuthSession.find_with_user(other.token)
    assert_not_nil AuthSession.find_with_user(token_of(bystander))
  ensure
    AuthUser.where(id: owners).delete_all if owners
  end
end
