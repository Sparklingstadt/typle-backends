require "test_helper"
require_relative "../auth_helper"

# GET /api/auth/get-session as server/internal/web/auth_getsession_test.go checks it, with the rows of a fake database
# (and of the real one at the end, when TYPLE_TEST_DATABASE_URL is set).
class AuthGetSessionTest < ActiveSupport::TestCase
  include AuthHelper

  def expect_no_store(answer)
    assert_equal "no-store", answer.headers["cache-control"]
    assert_equal "no-cache", answer.headers["pragma"]
    assert_equal "application/json", answer.headers["content-type"]
  end

  # The session and user of a 200 answer, as JSON.
  def answer_of(answer)
    assert_equal 200, answer.status, answer.body
    JSON.parse(answer.body)
  end

  test "without a cookie the session is null" do
    with_rows(rows_of("token", 3600)) do
      answer = auth_request("GET", "get-session")
      assert_equal [200, "null"], [answer.status, answer.body]
      expect_no_store(answer)
      assert_empty answer.set_cookies
      # A cookie whose signature does not check out is none.
      forged = auth_request("GET", "get-session", cookies: { TOKEN_COOKIE => Typle::Sessions.sign("token", "another secret") })
      assert_equal [200, "null"], [forged.status, forged.body]
      assert_empty forged.set_cookies
      # Only GET answers: POST and HEAD are paths authPaths does not allow.
      assert_equal 404, auth_request("POST", "get-session").status
      assert_equal 404, auth_request("HEAD", "get-session").status
      assert_equal 404, auth_request("GET", "get-session.json").status
    end
  end

  # The new cache is set through the session store, which removes the cache's chunks the request carries
  # (sessionStore.chunk of session-store.mjs).
  test "the cache's chunks the request carries are removed when the cache is set" do
    with_rows(rows_of("token", 3600)) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token").merge("#{DATA_COOKIE}.0" => "x"))
      assert_equal 200, answer.status
      assert_equal ["#{DATA_COOKIE}.0=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"], answer.set_cookies("#{DATA_COOKIE}.0")
      assert_equal ["#{DATA_COOKIE}.0", DATA_COOKIE], answer.set_cookies.map { |value| value.split("=").first }
    end
  end

  test "the row is read and the cache is set" do
    with_rows(rows_of("token", 3600)) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token"))
      # The members are in the order the adapter gives them.
      assert_equal '{"session":{"expiresAt":"2026-11-28T13:00:00.000Z","token":"token","createdAt":"2026-11-28T11:00:00.000Z",' \
                   '"updatedAt":"2026-11-28T11:00:00.000Z","ipAddress":"","userAgent":"Mozilla/5.0","userId":"github:1","id":"session-id"},' \
                   '"user":{"name":"Alice","email":"github:1@users.invalid","emailVerified":true,"image":null,' \
                   '"createdAt":"2026-11-27T12:00:00.000Z","updatedAt":"2026-11-27T12:00:00.000Z","id":"github:1"}}', answer.body
      assert_equal 200, answer.status
      expect_no_store(answer)
      cached = answer.set_cookies(DATA_COOKIE)
      assert_equal 1, cached.size, answer.set_cookies.inspect
      assert_includes cached[0], "; Max-Age=300; Path=/; HttpOnly; SameSite=Lax"
      value = cached[0].delete_prefix("#{DATA_COOKIE}=").split(";").first
      payload = Typle::CookieCache.decode(value, SECRET, AUTH_NOW)
      assert_equal %w[token github:1], [payload.session.token, payload.user.id]
      # The session is not extended: no session_token is set.
      assert_empty answer.set_cookies(TOKEN_COOKIE)
      # Every /api answer carries the headers of next.config.mjs and the backend's name.
      assert_equal %w[DENY rails], [answer.headers["x-frame-options"], answer.headers["x-typle-backend"]]
      assert_nil answer.headers["vary"]
    end
  end

  test "COOKIE_CACHE_SECONDS is the cache's Max-Age" do
    with_env("COOKIE_CACHE_SECONDS" => "7") do
      with_rows(rows_of("token", 3600)) do
        answer = auth_request("GET", "get-session", cookies: signed_token("token"))
        assert_includes answer.set_cookies(DATA_COOKIE)[0], "; Max-Age=7; Path=/"
      end
    end
  end

  test "the session is served from the cache" do
    rows = rows_of("token", 3600)
    with_rows(rows) do
      first = auth_request("GET", "get-session", cookies: signed_token("token"))
      cached = first.set_cookies(DATA_COOKIE)[0].delete_prefix("#{DATA_COOKIE}=").split(";").first

      rows.sessions.delete("token")
      answer = auth_request("GET", "get-session", cookies: signed_token("token").merge(DATA_COOKIE => cached))
      found = answer_of(answer)
      assert_equal %w[github:1 token], [found["user"]["id"], found["session"]["token"]]
      assert_empty answer.set_cookies
      expect_no_store(answer)

      # Without the row and without the cache, the session is gone.
      assert_equal "null", auth_request("GET", "get-session", cookies: signed_token("token")).body
      # The cache of another session is not used: it is removed and the row is read.
      mismatch = auth_request("GET", "get-session", cookies: signed_token("another").merge(DATA_COOKIE => cached))
      assert_equal "null", mismatch.body
      expect_removed(mismatch, DATA_COOKIE)
      # disableCookieCache reads the row (any value but an empty one is true, "false" too).
      assert_equal "null", auth_request("GET", "get-session?disableCookieCache=false", cookies: signed_token("token").merge(DATA_COOKIE => cached)).body
      assert_equal "token", answer_of(auth_request("GET", "get-session?disableCookieCache=", cookies: signed_token("token").merge(DATA_COOKIE => cached)))["session"]["token"]
    end
  end

  # getSession answers a cached session as parseCookieCachePayload's zod schemas give it back: the schemas' fields in
  # their order (id, createdAt, updatedAt, then the others), the email in lower case, and a date the cache left out
  # made now (z.date().default(() => new Date())), which Better Auth itself never leaves out.
  test "a cached session is answered as Better Auth's schemas read it" do
    session = %({"expiresAt":"2026-11-28T13:00:00Z","token":"token","ipAddress":null,"userAgent":"UA","userId":"github:1","id":"sid"})
    user = %({"name":"Alice","email":"GitHub:1@Users.Invalid","emailVerified":true,"image":"https://example.test/a.png","id":"github:1"})
    inner = %({"session":#{session},"user":#{user},"updatedAt":1,"version":"1"})
    expires_at = Typle::CookieCache.millis(AUTH_NOW) + 60_000
    signature = Typle::CookieCache.signature(SECRET, inner, expires_at)
    value = Base64.urlsafe_encode64(%({"session":#{inner},"expiresAt":#{expires_at},"signature":"#{signature}"}), padding: false)
    with_rows(AuthHelper::FakeRows.new) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token").merge(DATA_COOKIE => value))
      assert_equal '{"session":{"id":"sid","createdAt":"2026-11-28T12:00:00.000Z","updatedAt":"2026-11-28T12:00:00.000Z",' \
                   '"userId":"github:1","expiresAt":"2026-11-28T13:00:00.000Z","token":"token","ipAddress":null,"userAgent":"UA"},' \
                   '"user":{"id":"github:1","createdAt":"2026-11-28T12:00:00.000Z","updatedAt":"2026-11-28T12:00:00.000Z",' \
                   '"email":"github:1@users.invalid","emailVerified":true,"name":"Alice","image":"https://example.test/a.png"}}', answer.body
      assert_equal 200, answer.status
      assert_empty answer.set_cookies
    end
  end

  test "an expired row is null and removed" do
    rows = rows_of("token", -60)
    with_rows(rows) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token"))
      assert_equal [200, "null"], [answer.status, answer.body]
      expect_no_store(answer)
      expect_removed(answer, TOKEN_COOKIE)
      expect_removed(answer, DATA_COOKIE)
      expect_removed(answer, DONT_COOKIE)
      assert_equal ["token"], rows.deleted
      assert_empty rows.sessions
      # A row that is not there is removed from the cookies only.
      unknown = auth_request("GET", "get-session", cookies: signed_token("nobody"))
      assert_equal "null", unknown.body
      expect_removed(unknown, TOKEN_COOKIE)
      assert_equal ["token"], rows.deleted
    end
  end

  # deleteSessionCookie: session_token, session_data (an earlier removal of it dropped first), the session_data cookies
  # the request carries once more (sessionStore.clean(): the cookie and its chunks .0, .1, ...), then dont_remember.
  test "the cookies of an ended session are removed in Better Auth's order" do
    with_rows(AuthHelper::FakeRows.new) do
      answer = auth_request("GET", "get-session", headers: {
        "Cookie" => "#{TOKEN_COOKIE}=#{Typle::Sessions.sign("gone", SECRET)}; #{DATA_COOKIE}=x; #{DATA_COOKIE}.0=a; " \
                    "#{DATA_COOKIE}.01=b; #{DATA_COOKIE}.x=c; #{DATA_COOKIE}.1=d",
      })
      removed = ->(name) { "#{name}=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax" }
      assert_equal [removed.(TOKEN_COOKIE), removed.(DATA_COOKIE), removed.(DATA_COOKIE), removed.("#{DATA_COOKIE}.0"),
                    removed.("#{DATA_COOKIE}.1"), removed.(DONT_COOKIE)], answer.set_cookies
    end
  end

  test "a tampered cache is removed and the row is read" do
    with_rows(rows_of("token", 3600)) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token").merge(DATA_COOKIE => "eyJzZXNzaW9uIjp7fSwiZXhwaXJlc0F0IjoxLCJzaWduYXR1cmUiOiJ4In0"))
      assert_equal "Alice", answer_of(answer)["user"]["name"]
      # The cache that does not check out is removed, and the row's replaces it.
      found = answer.set_cookies(DATA_COOKIE)
      assert_equal 2, found.size, found.inspect
      assert found[0].start_with?("#{DATA_COOKIE}=; Max-Age=0;"), found[0]
      assert_includes found[1], "Max-Age=300"
    end
  end

  test "a browser that is not to remember gets no cache" do
    with_rows(rows_of("token", 3600)) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token").merge(DONT_COOKIE => Typle::Sessions.sign("true", SECRET)))
      assert_equal "github:1", answer_of(answer)["user"]["id"]
      assert_empty answer.set_cookies(DATA_COOKIE)
      # disableRefresh answers from the row without a new cache.
      fresh = auth_request("GET", "get-session?disableRefresh=true", cookies: signed_token("token"))
      answer_of(fresh)
      assert_empty fresh.set_cookies(DATA_COOKIE)
    end
  end

  test "when the database is down" do
    rows = rows_of("token", 3600)
    rows.find_error = RuntimeError.new("down")
    with_rows(rows) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token"))
      assert_equal [500, '{"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}'], [answer.status, answer.body]
      expect_no_store(answer)
      assert_empty answer.set_cookies
    end
    assert_equal ["auth.get-session"], @reports
  end

  # The removal of a cache that does not check out stays on the answer of a database that fails (an APIError keeps the
  # cookies set so far).
  test "a failure keeps the cookies set before it" do
    rows = rows_of("token", 3600)
    rows.find_error = RuntimeError.new("down")
    with_rows(rows) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token").merge(DATA_COOKIE => "x"))
      assert_equal 500, answer.status
      assert_equal ["#{DATA_COOKIE}=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"], answer.set_cookies
    end
  end

  # Better Auth does not start without BETTER_AUTH_SECRET or AUTH_URL: a 500 without a body (authReady).
  test "without the secret or AUTH_URL the answer is a 500 without a body" do
    [{ "BETTER_AUTH_SECRET" => " " }, { "AUTH_URL" => nil }].each do |change|
      with_env(change) do
        with_rows(rows_of("token", 3600)) do
          answer = auth_request("GET", "get-session", cookies: signed_token("token"))
          assert_equal [500, ""], [answer.status, answer.body], change.inspect
          assert_empty answer.set_cookies
        end
      end
    end
    assert_equal ["auth.start", "auth.start"], @reports
  end

  # Better Auth's get-session does not refuse the demo account; only the data's routes do (signedIn).
  test "the demo account is answered without DEMO_LOGIN" do
    rows = rows_of("token", 3600)
    rows.sessions["token"][1].id = "demo:shared"
    with_rows(rows) do
      assert_equal "demo:shared", answer_of(auth_request("GET", "get-session", cookies: signed_token("token")))["user"]["id"]
    end
  end

  test "over HTTPS the cookies are the secure ones" do
    with_env("AUTH_URL" => "https://typle.example") do
      with_rows(rows_of("token", 3600)) do
        answer = auth_request("GET", "get-session", base: "https://typle.example",
                                                    cookies: { "__Secure-#{TOKEN_COOKIE}" => Typle::Sessions.sign("token", SECRET) })
        answer_of(answer)
        found = answer.set_cookies("__Secure-#{DATA_COOKIE}")
        assert_equal 1, found.size
        assert_includes found[0], "; Max-Age=300; Path=/; HttpOnly; Secure; SameSite=Lax"
        # The plain cookie is no one's over HTTPS.
        assert_equal "null", auth_request("GET", "get-session", base: "https://typle.example", cookies: signed_token("token")).body
      end
    end
  end

  # The real tables answer as the fake rows do: a session is read and cached, and signing out deletes it.
  test "a real row" do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    owner = "rails-test:#{SecureRandom.hex(8)}"
    AuthUser.create_row(Typle::CookieCache::UserRow.new(id: owner, name: "Real", email: "#{owner}@users.invalid", email_verified: true))
    row = AuthSession.create_for(owner, Time.now + 3600, "", "Mozilla/5.0")
    answer = auth_request("GET", "get-session", cookies: signed_token(row.token))
    found = answer_of(answer)
    assert_equal [owner, row.token], [found["user"]["id"], found["session"]["token"]]
    assert_equal 1, answer.set_cookies(DATA_COOKIE).size
    out = auth_request("POST", "sign-out", cookies: signed_token(row.token))
    assert_equal 200, out.status, out.body
    assert_equal "null", auth_request("GET", "get-session", cookies: signed_token(row.token)).body
  ensure
    AuthUser.where(id: owner).delete_all if owner
  end

  # The Sparklingstadt ID login was removed in typle-r v2.72.0; a session made with it before is read until it ends.
  test "a session of a Sparklingstadt ID account still answers" do
    rows = rows_of("token", 3600)
    session, user = rows.sessions["token"]
    session.user_id = user.id = "sid:abc123"
    user.email = "sid:abc123@users.invalid"
    with_rows(rows) do
      answer = auth_request("GET", "get-session", cookies: signed_token("token"))
      assert_equal [200, "sid:abc123"], [answer.status, JSON.parse(answer.body).dig("user", "id")]
    end
  end
end
