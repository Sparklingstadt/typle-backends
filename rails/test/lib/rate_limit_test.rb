require "test_helper"

# Better Auth's rate limiter with typle-r's rules (server/internal/auth/ratelimit_test.go), and the made-up accounts of
# the local and demo logins (local_test.go).
class RateLimitTest < ActiveSupport::TestCase
  NOW = Time.utc(2026, 11, 28, 12)

  test "the demo login's rule, and a refused request does not extend the window" do
    limiter = Typle::RateLimit.new
    # /sign-in/demo: 20 a minute per address.
    20.times { |i| assert limiter.allow("/sign-in/demo", "1.1.1.1", NOW).first, "demo request #{i + 1} refused" }
    assert_equal [false, 60], limiter.allow("/sign-in/demo", "1.1.1.1", NOW)
    # Another address and another path count apart.
    assert limiter.allow("/sign-in/demo", "2.2.2.2", NOW).first
    assert limiter.allow("/get-session", "1.1.1.1", NOW).first
    # 59 s later the retry is 1 s, and after 61 s the request is allowed.
    assert_equal [false, 1], limiter.allow("/sign-in/demo", "1.1.1.1", NOW + 59)
    assert limiter.allow("/sign-in/demo", "1.1.1.1", NOW + 61).first
  end

  test "the default rule and Better Auth's special rules" do
    limiter = Typle::RateLimit.new
    now = NOW
    count = ->(path, n) { n.times.count { limiter.allow(path, "9.9.9.9", now).first } }
    assert_equal 1000, count.("/get-session", 1010)
    assert_equal 3, count.("/sign-in/local", 10)
    assert_equal 100, count.("/sign-in/social", 150)
    assert_equal 100, count.("/sign-out", 150)
    # The default window is 10 s.
    now += 10
    assert limiter.allow("/sign-out", "9.9.9.9", now).first
    # Paths of the 60 s rule that Better Auth has, though no route answers them.
    assert_equal 3, count.("/email-otp/request-password-reset", 5)
    assert_equal 3, count.("/forget-password/x", 5)
    assert_equal 3, count.("/sign-up/other", 5)
    # The email login's.
    %w[/sign-up/email /sign-in/email /confirm-email /request-password-reset].each { |path| assert_equal 30, count.(path, 40) }
  end

  test "without an address the path has one shared bucket" do
    limiter = Typle::RateLimit.new
    3.times { limiter.allow("/sign-in/local", nil, NOW) }
    assert_not limiter.allow("/sign-in/local", "", NOW).first
    assert limiter.allow("/sign-in/local", "3.3.3.3", NOW).first
  end

  # pruneMemoryStore: past MAX_ENTRIES the ended entries go, then the oldest made.
  test "the entries are kept to a number" do
    limiter = Typle::RateLimit.new(max_entries: 3)
    limiter.allow("/a", "1.1.1.1", NOW)
    limiter.allow("/b", "1.1.1.1", NOW + 5)
    limiter.allow("/sign-in/demo", "1.1.1.1", NOW + 5)
    limiter.allow("/c", "1.1.1.1", NOW + 5)
    # Four are past three: /a's window is over, so it goes, and the rest stay.
    limiter.allow("/d", "1.1.1.1", NOW + 11)
    assert_equal %w[/b /sign-in/demo /c /d], limiter.keys.map { |key| key.split("|").last }
    # None has ended: the oldest made goes.
    limiter.allow("/e", "1.1.1.1", NOW + 12)
    assert_equal %w[/sign-in/demo /c /d /e], limiter.keys.map { |key| key.split("|").last }
    # An entry whose window ended is made again, last (the memory store deletes it before it is set).
    limiter.allow("/c", "1.1.1.1", NOW + 15)
    assert_equal %w[/sign-in/demo /d /e /c], limiter.keys.map { |key| key.split("|").last }
  end

  test "the path below /api/auth as normalizePathname gives it" do
    { "/api/auth/get-session" => "/get-session", "/api/auth/unknown/" => "/unknown", "/api/auth/" => "/",
      "/api/auth//" => "/", "/api/auth/a//" => "/a" }.each do |path, want|
      assert_equal want, Typle::RateLimit.normalize_path(path), path
    end
  end

  test "the client address as getIP reads X-Forwarded-For" do
    {
      "203.0.113.9" => "203.0.113.9",
      " 203.0.113.9 " => "203.0.113.9",
      "::ffff:203.0.113.9" => "203.0.113.9",
      "::FFFF:203.0.113.9" => "203.0.113.9",
      "::ffff:cb00:7109" => "203.0.113.9",
      "2001:DB8::1" => "2001:0db8:0000:0000:0000:0000:0000:0000",
      "2001:db8:1:2:3:4:5:6" => "2001:0db8:0001:0002:0000:0000:0000:0000",
      "::1" => "0000:0000:0000:0000:0000:0000:0000:0000",
      # extractIPv4FromMapped takes the IPv4 tail of seven parts whose sixth is ffff, whatever comes before.
      "1:2:3:4:5:ffff:1.2.3.4" => "1.2.3.4",
      "" => nil,
      "not an address" => nil,
      "203.0.113.9, 10.0.0.1" => nil, # More than one: no trusted proxies, so none is trusted.
      "10.0.0.1," => "10.0.0.1",
      "01.2.3.4" => nil,
      "256.1.1.1" => nil,
      "1.2.3" => nil,
      "fe80::1%eth0" => nil,
      "1::2::3" => nil,
      "1:2:3:4:5:6:7:8:9" => nil,
      "::ffff:01.2.3.4" => nil,
      "12345::" => nil,
      "1.2.3.4/24" => nil,
    }.each do |header, want|
      got = Typle::RateLimit.client_ip(header)
      want.nil? ? assert_nil(got, header) : assert_equal(want, got, header)
    end
    assert_nil Typle::RateLimit.client_ip(nil)
  end

  test "the accounts of the made-up logins" do
    assert_equal ["github:0", "ローカル練習用", ""], Typle::MadeUpLogins::LOCAL_USER.to_a
    assert_equal ["demo:shared", "デモアカウント", ""], Typle::MadeUpLogins::DEMO_USER.to_a
    assert_equal "github:0@users.invalid", Typle::MadeUpLogins.account_email("github:0")
    assert_equal [30 * 24 * 3600, 48 * 3600], [Typle::MadeUpLogins::LOCAL_SESSION, Typle::MadeUpLogins::DEMO_SESSION]
    assert_equal ApplicationController::DEMO_ACCOUNT_ID, Typle::MadeUpLogins::DEMO_USER.id
  end
end
