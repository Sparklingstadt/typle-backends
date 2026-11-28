require "test_helper"

# The paths under /api/auth and the two other routes of the logins, before any of them is answered
# (TestUnknownAuthPathIsNotFound of server/internal/web/config_test.go).
class AuthRoutesTest < ActionDispatch::IntegrationTest
  SECURITY = {
    "X-Frame-Options" => "DENY",
    "X-Content-Type-Options" => "nosniff",
    "Referrer-Policy" => "strict-origin-when-cross-origin",
    "Permissions-Policy" => "camera=(), microphone=(), geolocation=()",
    "Content-Security-Policy" => "frame-ancestors 'none'; base-uri 'self'; object-src 'none'",
  }.freeze

  def check_headers(name)
    SECURITY.each { |header, value| assert_equal value, response.headers[header], "#{name} #{header}" }
    assert_equal "rails", response.headers["x-typle-backend"], name
  end

  test "an /api/auth path authPaths does not allow is 404 notFound" do
    with_env("TYPLE_BACKEND_COMPARE" => "1", "AUTH_URL" => "http://localhost:3000", "BETTER_AUTH_SECRET" => "s",
             "LOCAL_DEVELOPMENT_LOGIN" => nil, "DEMO_LOGIN" => nil) do
      [[:get, "/api/auth/list-sessions"], [:post, "/api/auth/sign-in/local"], [:post, "/api/auth/callback/github"],
       [:post, "/api/auth/sign-in/demo"], [:get, "/api/auth/sign-in/social"], [:delete, "/api/auth/x.json"],
       # Better Auth matches the path as it was received: Rails's router would take these slashes off.
       [:get, "/api/auth/get-session/"], [:get, "/api/auth//get-session"], [:post, "/api/auth/sign-out/"], [:get, "/api/auth/"],
       [:get, "/api/auth"]].each do |method, path|
        process method, path
        assert_equal 404, response.status, "#{method} #{path}"
        assert_equal "{\"error\":\"notFound\"}\n", response.body, "#{method} #{path}"
        check_headers("#{method} #{path}")
      end
    end
  end

  test "the other methods of the logins' own routes are 405 with Allow" do
    with_env("TYPLE_BACKEND_COMPARE" => "1", "AUTH_URL" => "http://localhost:3000") do
      { "/api/account/signout-everywhere" => [%i[get head put patch delete options], "POST"],
        "/api/demo/reset" => [%i[head post put patch delete options], "GET"] }.each do |path, (methods, allow)|
        methods.each do |method|
          process method, path
          assert_equal 405, response.status, "#{method} #{path}"
          assert_equal allow, response.headers["Allow"], "#{method} #{path}"
          assert_equal "{\"error\":\"methodNotAllowed\"}\n", response.body unless method == :head
          check_headers("#{method} #{path}")
        end
      end
    end
  end

  test "outside the comparison the logins' paths are 404 too" do
    with_env("TYPLE_BACKEND_COMPARE" => nil) do
      [[:get, "/api/auth/get-session"], [:patch, "/api/demo/reset"]].each do |method, path|
        process method, path
        assert_equal 404, response.status, "#{method} #{path}"
        assert_equal "{\"error\":\"notFound\"}\n", response.body
        check_headers("#{method} #{path}")
      end
    end
  end

  # The settings are read once for each set of values of the variables they read: a change of any one of them is seen.
  test "the settings follow every variable they read" do
    controller = ApplicationController.new
    with_env("AUTH_URL" => "http://127.0.0.1:3101", "COOKIE_CACHE_SECONDS" => "3", "NODE_ENV" => "production", "AUTH_GITHUB_ID" => "a",
             "AUTH_GITHUB_SECRET" => "b") do
      settings = controller.send(:login_settings)
      assert_equal 3, settings.cookie_cache_seconds
      assert_equal "production", settings.node_env
      assert_equal "a", settings.github.id
      ENV["COOKIE_CACHE_SECONDS"] = "4"
      ENV["AUTH_GITHUB_ID"] = "c"
      settings = ApplicationController.new.send(:login_settings)
      assert_equal 4, settings.cookie_cache_seconds
      assert_equal "c", settings.github.id
      assert_same settings, ApplicationController.new.send(:login_settings)
    end
  end
end
