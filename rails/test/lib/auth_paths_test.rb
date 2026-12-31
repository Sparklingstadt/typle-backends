require "test_helper"

# The /api/auth paths typle-r answers and the length of the cookie cache (server/internal/auth/paths_test.go).
class AuthPathsTest < ActiveSupport::TestCase
  test "only the paths of authPaths.ts are allowed, the made-up logins only while they are on" do
    [
      ["GET", "/api/auth/get-session", false, false, true],
      ["POST", "/api/auth/get-session", false, false, false],
      ["POST", "/api/auth/sign-out", false, false, true],
      ["POST", "/api/auth/sign-in/social", false, false, true],
      ["GET", "/api/auth/callback/github", false, false, true],
      ["GET", "/api/auth/callback/sid", false, false, false],
      ["GET", "/api/auth/callback/ffpf", false, false, false],
      ["POST", "/api/auth/sign-in/local", false, false, false],
      ["POST", "/api/auth/sign-in/local", true, false, true],
      ["POST", "/api/auth/sign-in/demo", false, true, true],
      ["POST", "/api/auth/sign-in/email", true, true, false],
      ["GET", "/api/auth/session", false, false, false],
      ["GET", "/api/auth", false, false, false],
      # Not in Go's table: the path is taken as it is received, so a trailing slash or HEAD is no allowed path.
      ["GET", "/api/auth/get-session/", false, false, false],
      ["HEAD", "/api/auth/get-session", false, false, false],
    ].each do |method, path, local, demo, want|
      assert_equal want, Typle::AuthPaths.allowed?(method, path, local, demo, false), "#{method} #{path} local=#{local} demo=#{demo}"
    end
    %w[/sign-up/email /sign-in/email /send-verification-email /confirm-email /request-password-reset /reset-password /change-password].each do |path|
      assert Typle::AuthPaths.allowed?("POST", "/api/auth#{path}", false, false, true), path
      assert_not Typle::AuthPaths.allowed?("POST", "/api/auth#{path}", true, true, false), path
      assert_not Typle::AuthPaths.allowed?("GET", "/api/auth#{path}", true, true, true), path
    end
  end

  test "COOKIE_CACHE_SECONDS may only shorten the cache, as a whole number of seconds from 1 to 300" do
    { "" => 300, nil => 300, "3" => 3, "300" => 300, "301" => 300, "0" => 300, "1.5" => 300, "-1" => 300, " 3" => 300,
      "007" => 7, "99999999999999999999" => 300, "３" => 300 }.each do |value, want|
      assert_equal want, Typle::AuthPaths.cookie_cache_seconds(value), value.inspect
    end
  end
end
