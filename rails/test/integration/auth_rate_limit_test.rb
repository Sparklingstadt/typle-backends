require "test_helper"
require_relative "../auth_helper"

# Better Auth's rate limiter over /api/auth (onRequestRateLimit), as server/internal/web/auth_ratelimit_test.go checks it.
class AuthRateLimitTest < ActiveSupport::TestCase
  include AuthHelper

  TOO_MANY = '{"message":"Too many requests. Please try again later."}'.freeze

  setup do
    ENV.update("LOCAL_DEVELOPMENT_LOGIN" => "1", "DEMO_LOGIN" => "1", "NODE_ENV" => "production")
  end

  def forwarded(ip) = { "X-Forwarded-For" => ip }

  # Better Auth's limiter is on only in production, over every /api/auth path.
  test "the rate limit answers 429 in production" do
    users = FakeUsers.new
    with_users(users) do
      3.times { |i| assert_equal 200, auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.1")).status, "request #{i}" }
      answer = auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.1"))
      assert_equal [429, TOO_MANY, "application/json", "10"],
                   [answer.status, answer.body, answer.headers["content-type"], answer.headers["x-retry-after"]]
      assert_equal "DENY", answer.headers["x-frame-options"], "the 429 lacks the security headers"
      assert_equal "rails", answer.headers["x-typle-backend"]
      assert_empty answer.set_cookies
      assert_equal 3, users.made.size
      # Another address has its own count, and so has another path.
      assert_equal 200, auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.2")).status
      assert_equal 200, auth_request("GET", "get-session", headers: forwarded("203.0.113.1")).status
    end
  end

  # The limiter runs before the path is judged: a path that is refused with 404 is counted too, and so is /api/auth/
  # itself. /api/auth is no Better Auth path.
  test "the rate limit counts every auth path" do
    with_users(FakeUsers.new) do
      100.times { |i| assert_equal 404, auth_request("GET", "unknown", headers: forwarded("203.0.113.1")).status, "request #{i}" }
      assert_equal 429, auth_request("GET", "unknown/", headers: forwarded("203.0.113.1")).status
      100.times { |i| assert_equal 404, auth_request("POST", "", headers: forwarded("203.0.113.1")).status, "request #{i}" }
      answer = auth_request("POST", "", headers: forwarded("203.0.113.1"))
      assert_equal [429, TOO_MANY], [answer.status, answer.body]
      response = Rack::MockRequest.new(Rails.application).request("GET", "#{BASE}/api/auth", "HTTP_X_FORWARDED_FOR" => "203.0.113.1")
      assert_equal [404, "{\"error\":\"notFound\"}\n"], [response.status, response.body]
    end
  end

  # A chain of addresses, or none, cannot be told apart: they share one bucket per path.
  test "the rate limit shares a bucket without one address" do
    with_users(FakeUsers.new) do
      3.times { auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.1, 10.0.0.1")) }
      assert_equal 429, auth_request("POST", "sign-in/local").status
    end
  end

  test "the rate limit ends with its window" do
    with_users(FakeUsers.new) do
      3.times { auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.1")) }
      assert_equal 429, auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.1")).status
      travel 10.seconds
      assert_equal 200, auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.1")).status
    end
  end

  test "the rate limit is off outside production" do
    [nil, "development", "test"].each do |env|
      with_env("NODE_ENV" => env) do
        with_users(FakeUsers.new) do
          10.times { |i| assert_equal 200, auth_request("POST", "sign-in/local", headers: forwarded("203.0.113.1")).status, "#{env.inspect} #{i}" }
        end
      end
    end
  end
end
