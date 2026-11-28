require "test_helper"

# Better Auth's cookie cache (the session_data cookie) and the attributes of its cookies, as
# server/internal/session/cache_test.go checks them, against the value Better Auth's own setCookieCache made
# (server/internal/session/testdata/compact-cache.json, written by scripts/make-cache-fixture.cjs).
class CookieCacheTest < ActiveSupport::TestCase
  FIXTURE = JSON.parse(File.read(Rails.root.join("../server/internal/session/testdata/compact-cache.json")))

  def fixture = FIXTURE

  def iso(value) = Time.iso8601(value)

  def now = Time.at(Rational(fixture["now"], 1000), in: "UTC")

  # The fixture's input as a payload, with the updatedAt Better Auth gave it (Date.now).
  def payload
    s = fixture["session"]
    u = fixture["user"]
    Typle::CookieCache::Payload.new(
      session: Typle::CookieCache::SessionRow.new(
        id: s["id"], token: s["token"], user_id: s["userId"], expires_at: iso(s["expiresAt"]), created_at: iso(s["createdAt"]),
        updated_at: iso(s["updatedAt"]), ip_address: s["ipAddress"], user_agent: s["userAgent"],
      ),
      user: Typle::CookieCache::UserRow.new(
        id: u["id"], name: u["name"], email: u["email"], email_verified: u["emailVerified"], image: u["image"],
        created_at: iso(u["createdAt"]), updated_at: iso(u["updatedAt"]),
      ),
      updated_at: fixture["now"],
      version: "1",
    )
  end

  def b64(text) = Base64.urlsafe_encode64(text, padding: false)

  def unb64(text) = Base64.urlsafe_decode64(text)

  test "Better Auth's value opens to the rows it was made from, until its last millisecond" do
    got = Typle::CookieCache.decode(fixture["cookie"]["value"], fixture["secret"], now)
    assert got, "Better Auth's value did not open"
    assert_equal payload, got
    ending = now + Rational(fixture["maxAge"])
    assert Typle::CookieCache.decode(fixture["cookie"]["value"], fixture["secret"], ending), "refused at its last millisecond"
    assert_nil Typle::CookieCache.decode(fixture["cookie"]["value"], fixture["secret"], ending + Rational(1, 1000)), "opened after its end"
  end

  test "made from the same rows at the same time, the value is Better Auth's own, byte for byte" do
    value = Typle::CookieCache.encode(payload, fixture["secret"], fixture["maxAge"], now)
    assert_equal payload, Typle::CookieCache.decode(value, fixture["secret"], now)
    assert_equal fixture["cookie"]["value"], value

    # Its signature checks out as decodeCookieCache checks it: over JSON.stringify({...session, expiresAt}).
    outer = unb64(value).force_encoding(Encoding::UTF_8)
    session = outer[/\A\{"session":(.*),"expiresAt":\d+,"signature":"[^"]*"\}\z/m, 1]
    parsed = JSON.parse(outer)
    signed = "#{session.delete_suffix("}")},\"expiresAt\":#{parsed["expiresAt"]}}"
    assert_equal b64(OpenSSL::HMAC.digest("SHA256", fixture["secret"], signed)), parsed["signature"]
    assert_equal fixture["now"] + (fixture["maxAge"] * 1000), parsed["expiresAt"]
  end

  test "an updatedAt and version left out are now and 1, and a max age that is not positive is 60 seconds" do
    bare = payload.dup.tap { |p| p.updated_at = nil; p.version = nil }
    value = Typle::CookieCache.encode(bare, fixture["secret"], 0, now)
    assert_equal fixture["cookie"]["value"].length, value.length
    parsed = JSON.parse(unb64(value))
    assert_equal fixture["now"], parsed["session"]["updatedAt"]
    assert_equal "1", parsed["session"]["version"]
    assert_equal fixture["now"] + 60_000, parsed["expiresAt"]
  end

  test "a value Better Auth would not answer from is refused" do
    good = fixture["cookie"]["value"]
    decoded = unb64(good)
    at = decoded.index('"signature":"') + '"signature":"'.length
    flipped = decoded.dup
    flipped[at] = flipped[at] == "A" ? "B" : "A"
    ended = payload.tap { |p| p.session.expires_at = now - Rational(1, 1000) }
    ended_value = Typle::CookieCache.encode(ended, fixture["secret"], 300, now)
    {
      "signature changed" => [b64(flipped), fixture["secret"], now],
      "other secret" => [good, "another secret", now],
      "empty secret" => [good, "", now],
      "cache ended" => [good, fixture["secret"], now + fixture["maxAge"] + 1],
      "session ended" => [ended_value, fixture["secret"], now],
      "not base64" => ["!!!#{good}", fixture["secret"], now],
      "not JSON" => [b64("not json"), fixture["secret"], now],
      "empty" => ["", fixture["secret"], now],
      "nil" => [nil, fixture["secret"], now],
      "no signature" => [b64(decoded.sub('"signature"', '"signatur"')), fixture["secret"], now],
      # Not in Go's table: keys are read exactly, and the payload must be an object.
      "key of another case" => [b64(decoded.sub('{"session"', '{"Session"')), fixture["secret"], now],
      "array" => [b64("[#{decoded}]"), fixture["secret"], now],
    }.each do |name, (value, secret, time)|
      assert_nil Typle::CookieCache.decode(value, secret, time), name
    end
  end

  # The payload is checked as parseCookieCachePayload checks it, signed properly so that only its shape is refused.
  test "a signed payload of the wrong shape or version is refused" do
    sign = lambda do |inner|
      expires = fixture["now"] + 300_000
      signature = b64(OpenSSL::HMAC.digest("SHA256", fixture["secret"], "#{inner.delete_suffix("}")},\"expiresAt\":#{expires}}"))
      b64(%({"session":#{inner},"expiresAt":#{expires},"signature":"#{signature}"}))
    end
    inner = Typle::CookieCache.output(payload).delete_suffix("}") + %(,"updatedAt":#{fixture["now"]},"version":"1"})
    assert Typle::CookieCache.decode(sign.(inner), fixture["secret"], now), "the payload as it is"
    assert Typle::CookieCache.decode(sign.(inner.sub(',"version":"1"', "")), fixture["secret"], now), "no version is 1"
    assert Typle::CookieCache.decode(sign.(inner.sub('"version":"1"', '"version":""')), fixture["secret"], now), "an empty version is 1"
    assert Typle::CookieCache.decode(sign.(inner.sub('"ipAddress":null,', "")), fixture["secret"], now), "a nullish field left out"
    {
      "version 2" => inner.sub('"version":"1"', '"version":"2"'),
      "version a number" => inner.sub('"version":"1"', '"version":1'),
      "updatedAt a string" => inner.sub(%("updatedAt":#{fixture["now"]}), %("updatedAt":"1")),
      "token a number" => inner.sub(/"token":"[^"]*"/, '"token":1'),
      "no user id" => inner.sub(/"id":"github:4242"\}/, '"x":1}'),
      "a date that is not ISO" => inner.sub("2026-12-28T01:02:03.004Z", "2026-12-28 01:02:03"),
      "a date of no day" => inner.sub("2026-12-28T01:02:03.004Z", "2026-02-30T01:02:03.004Z"),
      "emailVerified null" => inner.sub('"emailVerified":true', '"emailVerified":null'),
      "image a number" => inner.sub(/"image":"[^"]*"/, '"image":1'),
      "user null" => inner.sub(/"user":\{.*\},"updatedAt"/, '"user":null,"updatedAt"'),
    }.each do |name, changed|
      assert_not_equal inner, changed, name
      assert_nil Typle::CookieCache.decode(sign.(changed), fixture["secret"], now), name
    end
  end

  # base64Url.decode of @better-auth/utils: it reads up to the first "=", in the standard alphabet when there is no "-"
  # or "_", and drops the bits that make no whole byte. The value is URL-decoded first (better-call's getCookie).
  test "the value is read as Better Auth's base64Url.decode reads it" do
    good = fixture["cookie"]["value"]
    assert_operator good.length % 4, :!=, 1
    {
      "padding" => good + ("=" * ((4 - (good.length % 4)) % 4)),
      "after an equals sign" => "#{good}=whatever",
      "URL-encoded" => good.sub("e", "%65"),
      # Go refuses these two (its decoder wants a whole number of bytes); Better Auth's does not.
      "six more bits" => "#{good}A",
    }.each do |name, value|
      assert Typle::CookieCache.decode(value, fixture["secret"], now), name
    end
    standard = Base64.strict_encode64(%({"session":{},"expiresAt":1,"signature":"x"})).delete("=")
    assert_equal standard, Typle::CookieCache.base64_decode(standard).then { |bytes| Base64.strict_encode64(bytes).delete("=") }
    assert_nil Typle::CookieCache.base64_decode("ab+-")
  end

  # JSON.stringify writes < > & / U+2028 U+2029 and DEL as they are, the controls below U+0020 as \b \f \n \r \t or
  # lowercase \u00xx, and only " and \ escaped besides (Go's encoding/json escapes some of these, hence its jsWriter).
  test "strings are written as JSON.stringify writes them" do
    {
      "<a&b>/" => %("<a&b>/"),
      "  " => "\"  \"",
      "\u0001\u001f\u007f" => "\"\\u0001\\u001f\u007f\"",
      "\b\f\n\r\t" => %("\\b\\f\\n\\r\\t"),
      "\"\\" => %("\\"\\\\"),
      "テスト\u{1F600}" => "\"テスト\u{1F600}\"",
      "" => %(""),
    }.each do |text, want|
      assert_equal want, Typle::CookieCache.js_string(text), text.inspect
    end
    assert_raises(Typle::CookieCache::NotJson) { Typle::CookieCache.js_string("\xFF".b) }
    assert_raises(Typle::CookieCache::NotJson) { Typle::CookieCache.js_string("\xC3".dup.force_encoding(Encoding::UTF_8)) }
  end

  test "dates are written as toISOString writes them, to the millisecond" do
    assert_equal %("2026-11-28T01:02:03.004Z"), Typle::CookieCache.js_date(Time.utc(2026, 11, 28, 1, 2, 3, 4999))
    assert_equal %("2026-11-28T01:02:03.000Z"), Typle::CookieCache.js_date(Time.new(2026, 11, 28, 10, 2, 3, "+09:00"))
    assert_raises(Typle::CookieCache::NotJson) { Typle::CookieCache.js_date(Time.utc(10_000, 1, 1)) }
  end

  test "the output of get-session is the rows as the cache holds them" do
    output = Typle::CookieCache.output(payload)
    session = unb64(fixture["cookie"]["value"]).force_encoding(Encoding::UTF_8)[/\A\{"session":(\{"session":.*\}),"updatedAt"/, 1]
    assert_equal "#{session}}", output
  end

  test "the cookies carry the attributes getCookies gives them, in better-call's order" do
    token, data, dont_remember = Typle::AuthCookies.cookies(false, 3)
    assert_equal ["better-auth.session_token", 2_592_000], [token.name, token.max_age]
    assert_equal ["better-auth.session_data", 3], [data.name, data.max_age]
    assert_equal ["better-auth.dont_remember", nil], [dont_remember.name, dont_remember.max_age]
    [token, data, dont_remember].each do |cookie|
      assert_equal ["/", true, "Lax", false], [cookie.path, cookie.http_only, cookie.same_site, cookie.secure], cookie.name
    end
    assert_equal "better-auth.session_data=abc; Max-Age=3; Path=/; HttpOnly; SameSite=Lax", Typle::AuthCookies.set_cookie(data, "abc")
    assert_equal "better-auth.dont_remember=v; Path=/; HttpOnly; SameSite=Lax", Typle::AuthCookies.set_cookie(dont_remember, "v")
    assert_equal "better-auth.session_data=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", Typle::AuthCookies.expire(data)

    token, data, dont_remember = Typle::AuthCookies.cookies(true, 300)
    assert_equal %w[__Secure-better-auth.session_token __Secure-better-auth.session_data __Secure-better-auth.dont_remember],
                 [token.name, data.name, dont_remember.name]
    assert_equal 300, data.max_age
    [token, data, dont_remember].each { |cookie| assert cookie.secure, cookie.name }
    assert_equal "__Secure-better-auth.session_token=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax", Typle::AuthCookies.expire(token)
  end
end
