require "test_helper"

# The body of an /api/auth POST as better-call's getBody reads it, the truthiness and types originCheckMiddleware and
# zod see in it, the query as URLSearchParams reads it, and the origins and redirects Better Auth trusts
# (server/internal/web/auth_body.go and auth_signout.go).
class AuthBodyTest < ActiveSupport::TestCase
  def read(content_type, data) = Typle::AuthBody.read(content_type, data.b)

  def refusal(content_type, data)
    read(content_type, data)
    flunk "#{content_type.inspect} #{data.inspect} was read"
  rescue Typle::ApiError => e
    [e.status, e.body]
  end

  test "getBody refuses another type and JSON that does not parse" do
    assert_equal [415, '{"message":"Content-Type \"text/plain\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}'],
                 refusal("text/plain", "{}")
    assert_equal [415, '{"message":"Content-Type is required. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}'], refusal(nil, "x")
    assert_equal [400, '{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}'], refusal("application/json", "")
    assert_equal [400, '{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}'], refusal("Application/JSON ; x", "{} {}")
  end

  test "a body is undefined, or what JSON.parse gives" do
    none = read(nil, "")
    assert_not none.defined?
    assert_nil none.value
    assert_nil none.object
    assert_nil read("", "").value
    null = read("application/json", " null ")
    assert null.defined?
    assert_nil null.value
    assert_nil null.object
    body = read("application/json;charset=utf-8", "\xEF\xBB\xBF{\"a\":1,\"a\":[true],\"b\":\"\\ud800x\",\"c\":\"\\ud83d\\ude00\"}")
    assert_equal({ "a" => [true], "b" => "\u{FFFD}x", "c" => "\u{1F600}" }, body.object)
    assert_equal "{\"s\":\"\u{FFFD}\"}", read("application/json", "{\"s\":\"\xFF\"}").raw
    assert_equal "\\\\ud800", read("application/json", '"\\\\ud800"').raw[1..-2]
    assert_equal 1e400, read("application/json", "1e400").value
  end

  test "truthiness and types are JavaScript's" do
    [nil, false, "", 0, 0.0, -0.0].each { |value| assert_not Typle::AuthBody.truthy?(value), value.inspect }
    [true, "0", 1, -1.5, Float::INFINITY, [], {}].each { |value| assert Typle::AuthBody.truthy?(value), value.inspect }
    { nil => "null", true => "boolean", 1 => "number", 1.5 => "number", "a" => "string", [] => "array", {} => "object" }.each do |value, type|
      assert_equal type, Typle::AuthBody.js_type(value)
    end
    assert_equal "undefined", Typle::AuthBody.js_type(nil, defined: false)
  end

  test "the query is read as URLSearchParams reads it" do
    assert_nil Typle::AuthBody.query_value("", "callbackURL")
    assert_nil Typle::AuthBody.query_value("a=1", "callbackURL")
    assert_equal "https://x y", Typle::AuthBody.query_value("callbackURL=https%3A%2F%2Fx+y", "callbackURL")
    assert_equal "%zz\u{FFFD}", Typle::AuthBody.query_value("callback%55RL=%zz%ff", "callbackURL")
    assert_equal ["/a", ""], Typle::AuthBody.query_value("callbackURL=/a&&callbackURL", "callbackURL")
  end

  test "validation joins zod's issues as better-call does" do
    issues = Typle::AuthValidation.new
    assert issues.expect_object(Typle::AuthBody.new(true, { "a" => 1, "b" => nil }, "{}"), optional: false)
    issues.expect({ "a" => 1, "b" => nil }, "a", "string")
    issues.expect({ "a" => 1, "b" => nil }, "b", "boolean")
    issues.expect({ "a" => 1, "b" => nil }, "c", "string")
    error = assert_raises(Typle::ApiError) { issues.check! }
    assert_equal [400, '{"message":"[body.a] Invalid input: expected string, received number; [body.b] Invalid input: expected boolean, received null","code":"VALIDATION_ERROR"}'],
                 [error.status, error.body]
    nothing = Typle::AuthValidation.new
    assert nothing.expect_object(Typle::AuthBody.new(false, nil, nil), optional: true)
    nothing.check!
    assert_not nothing.expect_object(Typle::AuthBody.new(false, nil, nil), optional: false)
    assert_equal "[body] Invalid input: expected object, received undefined", nothing.issues.join
  end

  test "an APIError's body is { message, code } as JSON.stringify writes it" do
    assert_equal "{\"message\":\"a \\\"b\\\" <&> \u2028\",\"code\":\"X\"}", Typle::ApiError.new(403, "a \"b\" <&> \u2028", "X").body
    assert_equal '{"message":"m"}', Typle::ApiError.new(400, "m").body
  end

  test "origins are new URL(...).origin" do
    {
      "http://localhost:3000" => "http://localhost:3000",
      "HTTP://LOCALHOST:3000/x?y" => "http://localhost:3000",
      "https://typle.example:443/" => "https://typle.example",
      "http://[::1]:3000" => "http://[::1]:3000",
      " http://localhost:3000\t" => "http://localhost:3000",
      "http:\\\\localhost:3000" => "http://localhost:3000",
      "http:/localhost:3000" => "http://localhost:3000",
      "http://user:pw@localhost:3000/" => "http://localhost:3000",
      "/signin" => nil,
      "javascript:alert(1)" => nil,
      "ftp://localhost" => nil,
      "null" => nil,
      "" => nil,
    }.each do |raw, origin|
      origin.nil? ? assert_nil(Typle::AuthOrigin.of(raw), raw.inspect) : assert_equal(origin, Typle::AuthOrigin.of(raw), raw.inspect)
    end
  end

  test "a redirect is a safe path of this site or a URL at its origin" do
    origin = "http://localhost:3000"
    %w[/play /play?x=//evil.example#y /a?c=%2F /b#%5c http://localhost:3000/x http://LOCALHOST:3000].each do |url|
      assert Typle::AuthOrigin.trusted_redirect?(url, origin), url
    end
    ["//evil.example", "/\\evil.example", "/%2F/evil.example", "/a%2Fb?c", "/%5c", "/a\u0085", "/a\tb", "https://evil.example",
     "javascript:alert(1)", "http://localhost:3001", "relative"].each do |url|
      assert_not Typle::AuthOrigin.trusted_redirect?(url, origin), url.inspect
    end
  end
end
