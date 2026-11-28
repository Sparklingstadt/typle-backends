require "test_helper"
require_relative "../auth_helper"

# POST /api/auth/sign-out as server/internal/web/auth_signout_test.go checks it, and the body of an /api/auth POST as
# better-call reads it before any endpoint (TestAuthPostsReadTheirBodyAsBetterCallDoes and TestLoginMayOnlyComeBackToThisSite
# of auth_social_test.go, TestLoginsAndSignOutTakeAJSONBody of auth_login_test.go, and the body of body_test.go).
class AuthSignOutTest < ActiveSupport::TestCase
  include AuthHelper

  RELOGIN = "typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax".freeze

  def sign_out(cookies: signed_token("token"), headers: {}, body: nil, path: "sign-out")
    auth_request("POST", path, cookies: cookies, headers: headers, body: body)
  end

  def expect_answer(answer, status, body)
    assert_equal [status, body], [answer.status, answer.body]
    assert_equal "application/json", answer.headers["content-type"]
  end

  test "the row is deleted and the relogin cookie is left" do
    rows = rows_of("token", 3600)
    with_rows(rows) do
      answer = sign_out
      expect_answer(answer, 200, '{"success":true}')
      assert_equal ["token"], rows.deleted
      expect_removed(answer, TOKEN_COOKIE)
      expect_removed(answer, DATA_COOKIE)
      expect_removed(answer, DONT_COOKIE)
      assert_equal [RELOGIN], answer.set_cookies("typle-sid-relogin")
      # deleteSessionCookie, then the relogin cookie of sidRelogin's hook, in that order.
      assert_equal %W[#{TOKEN_COOKIE} #{DATA_COOKIE} #{DONT_COOKIE} typle-sid-relogin], answer.set_cookies.map { |value| value.split("=").first }
    end
  end

  test "the cache cookies the request carries are removed once more" do
    with_rows(rows_of("token", 3600)) do
      answer = sign_out(cookies: signed_token("token").merge(DATA_COOKIE => "x", "#{DATA_COOKIE}.0" => "y"))
      assert_equal %W[#{TOKEN_COOKIE} #{DATA_COOKIE} #{DATA_COOKIE} #{DATA_COOKIE}.0 #{DONT_COOKIE} typle-sid-relogin],
                   answer.set_cookies.map { |value| value.split("=").first }
    end
  end

  test "another origin is refused" do
    {
      "another origin" => { "Origin" => "https://evil.example" },
      "another port" => { "Origin" => "http://localhost:3001" },
      "another referer" => { "Origin" => nil, "Referer" => "https://evil.example/x" },
      "a path, not an origin" => { "Origin" => "/signin" },
    }.each do |name, headers|
      rows = rows_of("token", 3600)
      with_rows(rows) do
        answer = sign_out(headers: headers)
        expect_answer(answer, 403, '{"message":"Invalid origin","code":"INVALID_ORIGIN"}')
        assert_empty rows.deleted, name
        assert_equal 1, rows.sessions.size, name
        assert_empty answer.set_cookies, name
      end
    end
  end

  # Better Auth reads the Referer when there is no Origin, and checks neither without a Cookie header.
  test "the rules of the origin" do
    with_rows(rows_of("token", 3600)) do
      missing = '{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}'
      expect_answer(sign_out(headers: { "Origin" => nil }), 403, missing)
      expect_answer(sign_out(headers: { "Origin" => "null" }), 403, missing)
      # An empty Origin is none: the Referer is read.
      expect_answer(sign_out(headers: { "Origin" => "" }), 403, missing)
      assert_equal 200, sign_out(headers: { "Origin" => "", "Referer" => "#{BASE}/play" }).status
      assert_equal 200, sign_out(headers: { "Origin" => nil, "Referer" => "#{BASE}/settings?x=1" }).status
      # An Origin of the same site written otherwise (case, default port) is the same origin.
      assert_equal 200, sign_out(headers: { "Origin" => "HTTP://LOCALHOST:3000" }).status
      # "null" from a same-origin page is the request's own origin (Sec-Fetch-Site), which is the app's here.
      assert_equal 200, sign_out(headers: { "Origin" => "null", "Sec-Fetch-Site" => "same-origin", "Host" => "localhost:3000" }).status
      expect_answer(sign_out(headers: { "Origin" => "null", "Sec-Fetch-Site" => "same-origin", "Host" => "evil.example" }), 403,
                    '{"message":"Invalid origin","code":"INVALID_ORIGIN"}')
      # Any Cookie header asks for the check, whatever cookies it holds.
      expect_answer(sign_out(cookies: { "x" => "y" }, headers: { "Origin" => "https://evil.example" }), 403,
                    '{"message":"Invalid origin","code":"INVALID_ORIGIN"}')
    end
    with_env("AUTH_URL" => "http://localhost:80") do
      with_rows(rows_of("token", 3600)) do
        assert_equal 200, sign_out(headers: { "Origin" => "http://localhost" }).status
      end
    end
  end

  test "without a session the sign-out still answers" do
    rows = rows_of("token", 3600)
    with_rows(rows) do
      # No Cookie header: no origin is looked at.
      answer = sign_out(cookies: nil, headers: { "Origin" => nil })
      expect_answer(answer, 200, '{"success":true}')
      expect_removed(answer, TOKEN_COOKIE)
      assert_equal 1, answer.set_cookies("typle-sid-relogin").size
      assert_empty rows.deleted
      # A cookie that does not check out deletes nothing.
      forged = sign_out(cookies: { TOKEN_COOKIE => "token.xxxx" })
      assert_equal 200, forged.status
      assert_empty rows.deleted
    end
  end

  # A database that cannot delete the row does not stop the sign-out: the cookies go, and the failure is recorded.
  test "the sign-out goes on when the database fails" do
    rows = rows_of("token", 3600)
    rows.delete_error = RuntimeError.new("down")
    with_rows(rows) do
      answer = sign_out
      expect_answer(answer, 200, '{"success":true}')
      expect_removed(answer, TOKEN_COOKIE)
    end
    assert_equal ["auth.sign-out"], @reports
  end

  test "over HTTPS the relogin cookie is secure" do
    with_env("AUTH_URL" => "https://typle.example") do
      with_rows(rows_of("token", 3600)) do
        answer = auth_request("POST", "sign-out", base: "https://typle.example")
        assert_equal ["typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; Secure; SameSite=Lax"], answer.set_cookies("typle-sid-relogin")
        expect_removed_secure = answer.set_cookies("__Secure-#{TOKEN_COOKIE}")
        assert_equal ["__Secure-#{TOKEN_COOKIE}=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax"], expect_removed_secure
      end
    end
  end

  test "without the secret the answer is a 500 without a body" do
    with_env("BETTER_AUTH_SECRET" => nil) do
      with_rows(rows_of("token", 3600)) do
        answer = sign_out
        assert_equal [500, ""], [answer.status, answer.body]
        assert_empty answer.set_cookies
      end
    end
    assert_equal ["auth.start"], @reports
  end

  # better-call's getBody (allowedMediaTypes application/json): another Content-Type is 415, a body without one is 415
  # unless it is empty, and JSON that does not parse is 400. Then originCheckMiddleware looks at callbackURL.
  test "the body is read as better-call reads it" do
    not_json = '{"message":"Content-Type \"application/x-www-form-urlencoded\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}'
    plain = '{"message":"Content-Type \"Text/Plain; charset=utf-8\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}'
    no_type = '{"message":"Content-Type is required. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}'
    malformed = '{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}'
    untrusted = '{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}'
    [
      ["application/x-www-form-urlencoded", "provider=github", 415, not_json],
      ["Text/Plain; charset=utf-8", "{}", 415, plain],
      [nil, "{}", 415, no_type],
      ["", "{}", 415, no_type],
      ["application/json", "{", 400, malformed],
      ["application/json", "", 400, malformed],
      ["application/json; charset=utf-8", '{"provider":"github"} x', 400, malformed],
      ["application/json", "/* */ {}", 400, malformed],
      ["application/json", "[1,]", 400, malformed],
      ["application/json", '{"provider":"github","callbackURL":"https://evil.example"}', 403, untrusted],
      # A quote, escaped as JSON.stringify escapes it, and a Content-Type of bytes read as Latin-1.
      ["a\"b", "{}", 415, '{"message":"Content-Type \"a\\"b\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}'],
    ].each do |content_type, body, status, expected|
      rows = rows_of("token", 3600)
      with_rows(rows) do
        answer = sign_out(headers: { "Content-Type" => content_type }, body: body)
        assert_equal [status, expected], [answer.status, answer.body], "#{content_type.inspect} #{body.inspect}"
        assert_empty rows.deleted
        assert_empty answer.set_cookies
      end
    end
  end

  test "a JSON body is taken as JSON.parse takes it" do
    with_rows(rows_of("token", 3600)) do
      {
        # A byte order mark is dropped (request.json() decodes the bytes as UTF-8 first).
        "\xEF\xBB\xBF{}" => 200,
        # A lone surrogate is a string JSON.parse takes.
        '{"state":"\ud800"}' => 200,
        '{"state":"\\\\ud800"}' => 200,
        # Bytes that are not UTF-8 are U+FFFD.
        "{\"state\":\"\xFF\"}" => 200,
        # No body at all, without a Content-Type: undefined, which sign-out's optional schema takes.
        "" => 200,
      }.each do |body, status|
        content_type = body.empty? ? nil : "application/json"
        answer = sign_out(headers: { "Content-Type" => content_type }, body: body.b)
        assert_equal status, answer.status, "#{body.inspect}: #{answer.body}"
      end
    end
  end

  # A body past 1 MiB, or one that cannot be read, is no APIError: a 500 without a body or cookies.
  test "a body that cannot be read is a 500 without a body" do
    rows = rows_of("token", 3600)
    with_rows(rows) do
      answer = sign_out(headers: { "Content-Type" => "application/json" }, body: %({"a":"#{"x" * (1 << 20)}"}))
      assert_equal [500, ""], [answer.status, answer.body]
      assert_empty answer.set_cookies
      broken = Object.new
      def broken.read(*) = raise(IOError, "connection reset")
      def broken.rewind = nil
      answer = sign_out(headers: { "Content-Type" => "application/json" }, body: broken)
      assert_equal [500, ""], [answer.status, answer.body]
      assert_empty rows.deleted
    end
    assert_equal ["auth.body", "auth.body"], @reports
  end

  # originCheckMiddleware: callbackURL (of the body, or else of the query), redirectTo, errorCallbackURL and
  # newUserCallbackURL must be a safe path of this site or a URL at AUTH_URL's origin.
  test "the redirects must stay on this site" do
    invalid = ->(label, code) { %({"message":"Invalid #{label}","code":"#{code}"}) }
    callback = invalid.("callbackURL", "INVALID_CALLBACK_URL")
    [
      ['{"callbackURL":"https://evil.example/"}', "", 403, callback],
      ['{"callbackURL":"//evil.example"}', "", 403, callback],
      ['{"callbackURL":"/\\\\evil.example"}', "", 403, callback],
      ['{"callbackURL":"/%2F/evil.example"}', "", 403, callback],
      ['{"callbackURL":"javascript:alert(1)"}', "", 403, callback],
      ["{}", "?callbackURL=https%3A%2F%2Fevil.example", 403, callback],
      ['{"callbackURL":""}', "?callbackURL=https%3A%2F%2Fevil.example", 403, callback],
      ['{"errorCallbackURL":"https://evil.example"}', "", 403, invalid.("errorCallbackURL", "INVALID_ERROR_CALLBACK_URL")],
      ['{"newUserCallbackURL":"https://evil.example"}', "", 403, invalid.("newUserCallbackURL", "INVALID_NEW_USER_CALLBACK_URL")],
      ['{"redirectTo":"https://evil.example"}', "", 403, invalid.("redirectURL", "INVALID_REDIRECT_URL")],
      ['{"callbackURL":5}', "", 400, '{"message":"Invalid callbackURL: expected a string"}'],
      ['{"redirectTo":[]}', "", 400, '{"message":"Invalid redirectURL: expected a string"}'],
      ["{}", "?callbackURL=/a&callbackURL=/b", 400, '{"message":"Invalid callbackURL: expected a string"}'],
      # The first that fails is answered: callbackURL before errorCallbackURL.
      ['{"errorCallbackURL":"https://evil.example","callbackURL":"https://evil.example"}', "", 403, callback],
      # The URLs are looked at before the body's schema.
      ['{"callbackURL":"https://evil.example","state":1}', "", 403, callback],
    ].each do |body, query, status, expected|
      rows = rows_of("token", 3600)
      with_rows(rows) do
        answer = sign_out(path: "sign-out#{query}", headers: { "Content-Type" => "application/json" }, body: body)
        assert_equal [status, expected], [answer.status, answer.body], "#{body} #{query}"
        assert_empty rows.deleted
      end
    end
    ["/play", "#{BASE}/play", "http://LOCALHOST:3000/x", "/play?x=//evil.example#y", "  #{BASE}/x", "http:#{BASE.delete_prefix("http:")}/x",
     "http:\\\\localhost:3000/y"].each do |back|
      with_rows(rows_of("token", 3600)) do
        answer = sign_out(headers: { "Content-Type" => "application/json" }, body: JSON.generate("callbackURL" => back, "errorCallbackURL" => "/signin"))
        assert_equal 200, answer.status, "#{back}: #{answer.body}"
      end
    end
    # Falsy values are not looked at.
    with_rows(rows_of("token", 3600)) do
      answer = sign_out(headers: { "Content-Type" => "application/json" }, body: '{"callbackURL":"","redirectTo":0,"errorCallbackURL":false,"newUserCallbackURL":null}')
      assert_equal 200, answer.status, answer.body
    end
  end

  # sign-out's body schema: an optional object of callbackURL, disableRedirect and state.
  test "the body's schema" do
    {
      "[]" => "[body] Invalid input: expected object, received array",
      "null" => "[body] Invalid input: expected object, received null",
      '"x"' => "[body] Invalid input: expected object, received string",
      "1" => "[body] Invalid input: expected object, received number",
      '{"disableRedirect":"a","state":1}' => "[body.disableRedirect] Invalid input: expected boolean, received string; " \
                                             "[body.state] Invalid input: expected string, received number",
      '{"state":null}' => "[body.state] Invalid input: expected string, received null",
      '{"callbackURL":true}' => nil,
    }.each do |body, message|
      rows = rows_of("token", 3600)
      with_rows(rows) do
        answer = sign_out(headers: { "Content-Type" => "application/json" }, body: body)
        if message
          assert_equal [400, JSON.generate("message" => message, "code" => "VALIDATION_ERROR")], [answer.status, answer.body], body
          assert_empty answer.set_cookies
          assert_empty rows.deleted
        else
          # A callbackURL that is not a string is refused by originCheckMiddleware first.
          assert_equal [400, '{"message":"Invalid callbackURL: expected a string"}'], [answer.status, answer.body]
        end
      end
    end
    with_rows(rows_of("token", 3600)) do
      answer = sign_out(headers: { "Content-Type" => "application/json" }, body: '{"callbackURL":"/","disableRedirect":true,"state":"s","other":[1]}')
      expect_answer(answer, 200, '{"success":true}')
    end
  end
end
