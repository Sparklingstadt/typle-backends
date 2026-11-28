require "test_helper"

# The login settings of the environment beyond AUTH_URL, BETTER_AUTH_SECRET and DEMO_LOGIN (sessions_test.rb checks
# those), as server/internal/web/config_test.go checks them.
class LoginSettingsTest < ActiveSupport::TestCase
  def read(env) = Typle::LoginSettings.read(env)

  test "the local login is on only for plain http to this machine or a private address LOCAL_DEVELOPMENT_LAN_HOST names" do
    {
      "127" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1" }, "http://127.0.0.1:3101", true],
      "localhost" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1" }, "http://localhost", true],
      "ipv6" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1" }, "http://[::1]:3000", true],
      "https" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1" }, "https://127.0.0.1", false],
      "vercel" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1", "VERCEL" => "1" }, "http://127.0.0.1", false],
      "lan without host" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1" }, "http://192.168.1.5", false],
      "lan with host" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1", "LOCAL_DEVELOPMENT_LAN_HOST" => "192.168.1.5" }, "http://192.168.1.5", true],
      "public" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1", "LOCAL_DEVELOPMENT_LAN_HOST" => "8.8.8.8" }, "http://8.8.8.8", false],
      "off" => [{}, "http://127.0.0.1", false],
      # Not in Go's table: the other private ranges, a leading zero, and no AUTH_URL at all.
      "ten" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1", "LOCAL_DEVELOPMENT_LAN_HOST" => "10.0.0.2" }, "http://10.0.0.2:3000", true],
      "172.16" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1", "LOCAL_DEVELOPMENT_LAN_HOST" => "172.16.0.1" }, "http://172.16.0.1", true],
      "172.32" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1", "LOCAL_DEVELOPMENT_LAN_HOST" => "172.32.0.1" }, "http://172.32.0.1", false],
      "leading zero" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1", "LOCAL_DEVELOPMENT_LAN_HOST" => "192.168.01.5" }, "http://192.168.01.5", false],
      "no AUTH_URL" => [{ "LOCAL_DEVELOPMENT_LOGIN" => "1" }, nil, false],
    }.each do |name, (env, base, want)|
      assert_equal want, read(env.merge("AUTH_URL" => base)).local_login, name
    end
  end

  test "the providers are on only with every one of their settings" do
    env = { "AUTH_URL" => "http://localhost:3000", "AUTH_GITHUB_ID" => "id", "AUTH_GITHUB_SECRET" => "s", "AUTH_SID_ISSUER" => "https://sid",
            "AUTH_SID_ID" => "x", "AUTH_SID_SECRET" => "y", "CRON_SECRET" => "c", "COOKIE_CACHE_SECONDS" => "3" }
    settings = read(env)
    assert_equal Typle::LoginSettings::OAuthClient.new("id", "s"), settings.github
    assert_equal Typle::LoginSettings::SidConfig.new("https://sid", "x", "y"), settings.sid
    assert_equal "c", settings.cron_secret
    assert_equal 3, settings.cookie_cache_seconds
    settings = read(env.except("AUTH_GITHUB_SECRET", "AUTH_SID_SECRET"))
    assert_nil settings.github
    assert_nil settings.sid
    assert_equal 300, read({}).cookie_cache_seconds
    assert_equal "", read({}).cron_secret
  end

  test "NODE_ENV is read as it is" do
    ["", "production", "development"].each { |value| assert_equal value, read("NODE_ENV" => value).node_env }
    assert_equal "", read({}).node_env
  end

  # Go's Login is there without AUTH_URL too (BaseURL nil): the routes that need the login answer 503 authUnavailable,
  # and /api/auth still knows whether the demo login is on.
  test "without AUTH_URL the settings are there but not ready" do
    settings = read("DEMO_LOGIN" => "1", "BETTER_AUTH_SECRET" => "s")
    assert_not settings.ready?
    assert_nil settings.origin
    assert settings.demo_login
    assert_not settings.local_login
    assert read("AUTH_URL" => "http://127.0.0.1:3101").ready?
  end
end
