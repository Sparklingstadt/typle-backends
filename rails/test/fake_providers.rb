require "securerandom"
require_relative "fake_http"

# The fake provider of the callback tests (fakeGithub of server/internal/web/auth_callback_test.go): a GitHub whose token
# endpoint and /user answer what the test sets. The including test keeps @servers, closed when it ends.
module FakeProviders
  # GitHub's token endpoint and /user, and the requests they had.
  class Github
    attr_accessor :token_answer, :token_status, :profile, :user_status
    attr_reader :server, :token_requests, :user_requests

    def initialize
      @token_answer = '{"access_token":"gho_t","token_type":"bearer","scope":""}'
      @token_status = 200
      @user_status = 200
      @token_requests = []
      @user_requests = []
      @server = FakeHttp.new do |request|
        headers = { "Content-Type" => "application/json; charset=utf-8" }
        if request.method == "POST" && request.path == "/login/oauth/access_token"
          token_requests << request
          [token_status, headers, token_answer]
        elsif request.method == "GET" && request.path == "/user"
          user_requests << request
          [user_status, headers, profile]
        else
          [404, headers, ""]
        end
      end
    end

    def url = server.url
  end

  # A fake GitHub, which the GitHub login (AUTH_GITHUB_*) talks to.
  def fake_github
    github = Github.new
    @servers << github.server
    ENV.update("AUTH_GITHUB_ID" => "github-client", "AUTH_GITHUB_SECRET" => "github-secret")
    Typle::Social.github_endpoints = Typle::Social::GithubEndpoints.new(
      authorize: "#{github.url}/login/oauth/authorize", token: "#{github.url}/login/oauth/access_token", user: "#{github.url}/user",
    )
    github
  end

  def random_github_id = (SecureRandom.random_number(1 << 52) + 1).to_s
end
