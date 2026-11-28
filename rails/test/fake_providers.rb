require "securerandom"
require_relative "fake_http"
require_relative "jwt_helper"

# The fake providers of the callback tests (fakeGithub and fakeSIDServer of server/internal/web/auth_callback_test.go):
# a GitHub whose token endpoint and /user answer what the test sets, and a Sparklingstadt ID like tests/e2e/fakeSid.cjs
# of typle-r (discovery, an ES256 key set, a token endpoint that checks the client (client_secret_basic) and the PKCE
# verifier and answers an ID token with the login's nonce). The including test keeps @servers, closed when it ends.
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

  # A Sparklingstadt ID: discovery, an ES256 key set, and a token endpoint for the client sid-client. key is the key
  # set's, signer what signs the ID tokens; identity the claims of the user, which change may alter (emptying them
  # leaves the ID token out).
  class Sid
    include JwtHelper

    attr_accessor :signer, :identity, :change
    attr_reader :server, :key, :token_requests

    def initialize
      @key = new_ec_key
      @signer = @key
      @identity = {}
      @token_requests = []
      @server = FakeHttp.new { |request| answer(request) }
    end

    def url = server.url

    # Makes the fake answer the login whose authorization query is query: its nonce and PKCE challenge.
    def expect(query)
      @nonce = query["nonce"]
      @challenge = query["code_challenge"]
    end

    private

    def json(status, value) = [status, { "Content-Type" => "application/json" }, JSON.generate(value)]

    def answer(request)
      case request.path
      when "/.well-known/openid-configuration"
        json(200, "issuer" => url, "authorization_endpoint" => "#{url}/authorize", "token_endpoint" => "#{url}/token", "jwks_uri" => "#{url}/jwks",
                  "userinfo_endpoint" => "#{url}/userinfo", "id_token_signing_alg_values_supported" => ["ES256"])
      when "/jwks"
        json(200, "keys" => [jwk_of(key, "e2e").merge("alg" => "ES256", "use" => "sig")])
      when "/token" then token(request)
      else json(404, "error" => "not_found")
      end
    end

    def token(request)
      token_requests << request
      form = URI.decode_www_form(request.body).to_h
      return json(401, "error" => "invalid_client") if request.headers["authorization"] != "Basic #{Base64.strict_encode64("sid-client:sid-secret")}"
      if form["code"] != "good" || Typle::Social.code_challenge(form["code_verifier"].to_s) != @challenge ||
         form["redirect_uri"] != "#{AuthHelper::BASE}/api/auth/callback/sid"
        return json(400, "error" => "invalid_grant")
      end

      now = Time.now.to_i
      claims = { "iss" => url, "aud" => "sid-client", "iat" => now, "exp" => now + 300, "auth_time" => now, "nonce" => @nonce }.merge(identity)
      change&.call(claims)
      answer = { "access_token" => "at", "token_type" => "Bearer", "expires_in" => 300 }
      answer["id_token"] = sign_jwt(signer, { "alg" => "ES256", "kid" => "e2e", "typ" => "JWT" }, claims) unless claims.empty?
      json(200, answer)
    end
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

  # A fake Sparklingstadt ID, which the Sparklingstadt ID login (AUTH_SID_*) talks to.
  def fake_sid
    sid = Sid.new
    @servers << sid.server
    ENV.update("AUTH_SID_ISSUER" => sid.url, "AUTH_SID_ID" => "sid-client", "AUTH_SID_SECRET" => "sid-secret")
    sid
  end

  def random_github_id = (SecureRandom.random_number(1 << 52) + 1).to_s

  def random_sub = "rails#{SecureRandom.hex(8)}"
end
