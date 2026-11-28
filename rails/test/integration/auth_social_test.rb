require "test_helper"
require_relative "../auth_helper"
require_relative "../fake_http"

# POST /api/auth/sign-in/social as server/internal/web/auth_social_test.go checks it: signInSocial for GitHub and
# Sparklingstadt ID, the state it keeps, originCheckMiddleware, typle-r's before hooks and the body schema.
class AuthSocialTest < ActiveSupport::TestCase
  include AuthHelper

  STATE_COOKIE = "better-auth.state".freeze
  GITHUB_ID = "github-client".freeze
  NOT_FOUND = '{"message":"Provider not found","code":"PROVIDER_NOT_FOUND"}'.freeze

  # The verification rows a login start makes (verificationStore).
  class FakeVerifications
    attr_accessor :create_error
    attr_reader :rows

    def initialize
      @rows = []
    end

    def create(identifier, value, expires_at)
      raise create_error if create_error

      rows << [identifier, value, expires_at]
      nil
    end
  end

  setup { @servers = [] }
  teardown { @servers.each(&:close) }

  def with_github = ENV.update("AUTH_GITHUB_ID" => GITHUB_ID, "AUTH_GITHUB_SECRET" => "github-secret")

  # Runs the block at AUTH_NOW with store as the verification rows (and a database only when database).
  def with_verifications(store, database: true, &block)
    travel_to(AUTH_NOW) do
      Typle::DatabaseUrl.stub(:configured?, database) do
        AuthVerification.stub(:create_row, ->(*args) { store.create(*args) }) do
          Typle::Report.stub(:failure, ->(_, _, operation) { @reports << operation }, &block)
        end
      end
    end
  end

  # A POST to /api/auth/sign-in/social from the app's own origin with this body.
  def social_login(store, body, database: true, **options)
    headers = { "Content-Type" => "application/json" }.merge(options.delete(:headers) || {})
    with_verifications(store, database: database) { auth_request("POST", "sign-in/social#{options.delete(:query)}", body: body, headers: headers, **options) }
  end

  def expect_auth_error(answer, status, body)
    assert_equal [status, body, "application/json"], [answer.status, answer.body, answer.headers["content-type"]]
  end

  # Checks the answer of a login that went to its provider, and returns the provider's URL, its query and the state the
  # verification row holds (startedLogin).
  def started_login(answer, store)
    assert_equal 200, answer.status, answer.body
    url = JSON.parse(answer.body)["url"]
    assert_equal %({"url":#{JSON.generate(url)},"redirect":true}), answer.body
    assert_equal url, answer.headers["location"]
    provider = URI.parse(url)
    query = URI.decode_www_form(provider.query).to_h
    state = query["state"]
    assert_equal 1, store.rows.size
    identifier, value, expires_at = store.rows.first
    assert_equal ["auth-state:#{state}", AUTH_NOW + 600], [identifier, expires_at]
    data = Typle::OAuthState.parse(value, state)
    assert_equal [state, Typle::CookieCache.millis(AUTH_NOW) + 600_000, 128], [data.oauth_state, data.expires_at, data.code_verifier.length]
    assert_equal ["S256", Typle::Social.code_challenge(data.code_verifier)], [query["code_challenge_method"], query["code_challenge"]]
    assert_equal ["#{STATE_COOKIE}=#{Typle::Sessions.sign(state, SECRET)}; Max-Age=300; Path=/; HttpOnly; SameSite=Lax"], answer.set_cookies
    [provider, query, data, value]
  end

  test "a GitHub login starts" do
    with_github
    store = FakeVerifications.new
    answer = social_login(store, '{"provider":"github","callbackURL":"/play","errorCallbackURL":"/signin"}')
    provider, query, data, value = started_login(answer, store)
    assert_equal "https://github.com/login/oauth/authorize", "#{provider.scheme}://#{provider.host}#{provider.path}"
    assert_equal ["code", GITHUB_ID, "#{BASE}/api/auth/callback/github"], query.values_at("response_type", "client_id", "redirect_uri")
    assert_empty query.keys & %w[scope nonce prompt]
    assert_equal ["/play", "/signin", nil], [data.callback_url, data.error_url, data.id_token_nonce]
    # The value is JSON.stringify's: the keys in generateState's order.
    assert_equal %({"callbackURL":"/play","codeVerifier":"#{data.code_verifier}","errorURL":"/signin","expiresAt":#{data.expires_at},) +
                 %("oauthState":"#{data.oauth_state}"}), value
  end

  # What else the body may ask of the authorization URL (scopes, loginHint, additionalParams), the redirect it may turn
  # off, and the callbackURL that defaults to AUTH_URL.
  test "a GitHub login takes the body's parameters" do
    with_github
    store = FakeVerifications.new
    answer = social_login(store, '{"provider":"github","scopes":["read:user"],"loginHint":"alice","additionalParams":{"allow_signup":"false"},' \
                                 '"newUserCallbackURL":"/welcome","requestSignUp":true,"additionalData":{"from":"menu"}}')
    _, query, data, value = started_login(answer, store)
    assert_equal ["read:user", "alice", "false"], query.values_at("scope", "login_hint", "allow_signup")
    assert_equal [BASE, "/welcome", true], [data.callback_url, data.new_user_url, data.request_sign_up]
    assert value.start_with?('{"from":"menu","callbackURL":"http://localhost:3000",'), value

    store = FakeVerifications.new
    answer = social_login(store, '{"provider":"github","disableRedirect":true}')
    assert_equal 200, answer.status
    assert answer.body.end_with?('","redirect":false}'), answer.body
    assert_nil answer.headers["location"]
    assert_equal 1, store.rows.size
  end

  # A Sparklingstadt ID whose discovery document can be broken.
  def sid_server
    broken = [false]
    server = FakeHttp.new do |request|
      if request.path != "/.well-known/openid-configuration" || broken[0]
        [503, {}, ""]
      else
        [200, { "Content-Type" => "application/json" },
         %({"issuer":"#{server.url}","authorization_endpoint":"#{server.url}/authorize","token_endpoint":"#{server.url}/token",) +
           %("jwks_uri":"#{server.url}/jwks","id_token_signing_alg_values_supported":["RS256"]})]
      end
    end
    @servers << server
    ENV.update("AUTH_SID_ISSUER" => server.url, "AUTH_SID_ID" => "sid-client", "AUTH_SID_SECRET" => "sid-secret")
    [server, broken]
  end

  test "a Sparklingstadt ID login starts with a nonce, and asks for the password after a sign-out" do
    server, broken = sid_server

    # A Sparklingstadt ID that cannot be reached is no provider (genericOAuth skips it), and it is asked again next time.
    broken[0] = true
    store = FakeVerifications.new
    answer = social_login(store, '{"provider":"sid","callbackURL":"/play"}')
    expect_auth_error(answer, 404, NOT_FOUND)
    assert_empty store.rows
    assert_empty answer.set_cookies
    assert_equal ["auth.sign-in.social.discovery"], @reports
    broken[0] = false

    answer = social_login(store, '{"provider":"sid","callbackURL":"/play","errorCallbackURL":"/signin"}')
    provider, query, data, = started_login(answer, store)
    assert_equal "#{server.url}/authorize", "#{provider.scheme}://#{provider.host}:#{provider.port}#{provider.path}"
    assert_equal ["sid-client", "openid email profile", "#{BASE}/api/auth/callback/sid"], query.values_at("client_id", "scope", "redirect_uri")
    assert_not query.key?("prompt")
    assert_equal 32, data.id_token_nonce.length
    assert_equal data.id_token_nonce, query["nonce"]

    # After a sign-out the relogin cookie is there (any value), and the login asks for the password.
    store = FakeVerifications.new
    answer = social_login(store, '{"provider":"sid","callbackURL":"/play"}', cookies: { "typle-sid-relogin" => "1" })
    _, query, = started_login(answer, store)
    assert_equal "login", query["prompt"]
    # An additionalParams the relogin hook spreads: its prompt replaced in its place.
    store = FakeVerifications.new
    answer = social_login(store, '{"provider":"sid","additionalParams":{"prompt":"none","ui_locales":"ja"}}', cookies: { "typle-sid-relogin" => "" })
    url = JSON.parse(answer.body)["url"]
    assert url.end_with?("&prompt=login&ui_locales=ja"), url
    # GitHub is not asked for it.
    with_github
    store = FakeVerifications.new
    answer = social_login(store, '{"provider":"github"}', cookies: { "typle-sid-relogin" => "1" })
    _, query, = started_login(answer, store)
    assert_not query.key?("prompt")
  end

  # originCheckMiddleware: callbackURL (of the body, or else of the query), redirectTo, errorCallbackURL and
  # newUserCallbackURL must be a safe path of this site or a URL at AUTH_URL's origin.
  test "a login may only come back to this site" do
    with_github
    invalid_callback = '{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}'
    [
      ['{"provider":"github","callbackURL":"https://evil.example/"}', "", 403, invalid_callback],
      ['{"provider":"github","callbackURL":"//evil.example"}', "", 403, invalid_callback],
      ['{"provider":"github","callbackURL":"/\\\\evil.example"}', "", 403, invalid_callback],
      ['{"provider":"github","callbackURL":"/%2F/evil.example"}', "", 403, invalid_callback],
      ['{"provider":"github","callbackURL":"javascript:alert(1)"}', "", 403, invalid_callback],
      ['{"provider":"github"}', "?callbackURL=https%3A%2F%2Fevil.example", 403, invalid_callback],
      ['{"provider":"github","errorCallbackURL":"https://evil.example"}', "", 403, '{"message":"Invalid errorCallbackURL","code":"INVALID_ERROR_CALLBACK_URL"}'],
      ['{"provider":"github","newUserCallbackURL":"https://evil.example"}', "", 403,
       '{"message":"Invalid newUserCallbackURL","code":"INVALID_NEW_USER_CALLBACK_URL"}'],
      ['{"provider":"github","redirectTo":"https://evil.example"}', "", 403, '{"message":"Invalid redirectURL","code":"INVALID_REDIRECT_URL"}'],
      ['{"provider":"github","callbackURL":5}', "", 400, '{"message":"Invalid callbackURL: expected a string"}'],
      ['{"provider":"github"}', "?callbackURL=/a&callbackURL=/b", 400, '{"message":"Invalid callbackURL: expected a string"}'],
      # The first that fails is answered: callbackURL before errorCallbackURL.
      ['{"provider":"github","errorCallbackURL":"https://evil.example","callbackURL":"https://evil.example"}', "", 403, invalid_callback],
      # The URLs are looked at before the idToken is refused.
      ['{"provider":"github","callbackURL":"https://evil.example","idToken":{"token":"x"}}', "", 403, invalid_callback],
    ].each do |body, query, status, expected|
      store = FakeVerifications.new
      answer = social_login(store, body, query: query)
      assert_equal [status, expected], [answer.status, answer.body], "#{body} #{query}"
      assert_empty store.rows
    end
    ["/play", "#{BASE}/play", "http://LOCALHOST:3000/x", "/play?x=//evil.example#y"].each do |back|
      store = FakeVerifications.new
      answer = social_login(store, %({"provider":"github","callbackURL":"#{back}","errorCallbackURL":"/signin"}))
      _, _, data, = started_login(answer, store)
      assert_equal back, data.callback_url
    end
  end

  test "a login with an ID token is refused" do
    with_github
    ['{"provider":"github","idToken":{"token":"x"}}', '{"provider":"google","idToken":null}', '{"provider":5,"idToken":1}'].each do |body|
      store = FakeVerifications.new
      expect_auth_error(social_login(store, body), 400, '{"message":"A login starts at the provider"}')
      assert_empty store.rows
    end
  end

  test "an unknown provider is not found" do
    with_github
    expect_auth_error(social_login(FakeVerifications.new, '{"provider":"google"}'), 404, NOT_FOUND)
    # A provider that is not configured is none.
    expect_auth_error(social_login(FakeVerifications.new, '{"provider":"sid"}'), 404, NOT_FOUND)
    ENV.delete("AUTH_GITHUB_SECRET")
    expect_auth_error(social_login(FakeVerifications.new, '{"provider":"github"}'), 404, NOT_FOUND)
  end

  # validationAnswer: better-call's 400 for a body its schema refuses.
  def validation_answer(message) = %({"message":#{JSON.generate(message)},"code":"VALIDATION_ERROR"})

  # The body is checked as socialSignInBodySchema checks it (zod's messages, as better-call joins them), after the URLs.
  test "the body is validated" do
    with_github
    {
      "" => "[body] Invalid input: expected object, received undefined",
      "[]" => "[body] Invalid input: expected object, received array",
      '"github"' => "[body] Invalid input: expected object, received string",
      "null" => "[body] Invalid input: expected object, received null",
      "{}" => "[body.provider] Invalid input",
      '{"provider":true}' => "[body.provider] Invalid input",
      '{"provider":"github","callbackURL":0}' => "[body.callbackURL] Invalid input: expected string, received number",
      '{"provider":"github","disableRedirect":"x","scopes":[1,"a",{}],"loginHint":3}' =>
        "[body.disableRedirect] Invalid input: expected boolean, received string; " \
        "[body.scopes.0] Invalid input: expected string, received number; [body.scopes.2] Invalid input: expected string, received object; " \
        "[body.loginHint] Invalid input: expected string, received number",
      '{"requestSignUp":1,"newUserCallbackURL":false,"errorCallbackURL":null}' =>
        "[body.newUserCallbackURL] Invalid input: expected string, received boolean; " \
        "[body.errorCallbackURL] Invalid input: expected string, received null; [body.provider] Invalid input; " \
        "[body.requestSignUp] Invalid input: expected boolean, received number",
      '{"provider":"github","scopes":"a"}' => "[body.scopes] Invalid input: expected array, received string",
      '{"provider":"github","additionalParams":{"b":"1","a":2}}' => "[body.additionalParams.a] Invalid input: expected string, received number",
      '{"provider":"github","additionalParams":[]}' => "[body.additionalParams] Invalid input: expected record, received array",
      '{"provider":"github","additionalParams":{"state":"x"}}' => "[body.additionalParams] additionalParams cannot include reserved OAuth " \
                                                                 "parameters: state, client_id, redirect_uri, response_type, code_challenge, " \
                                                                 "code_challenge_method, nonce, scope",
      '{"provider":"github","additionalData":"x"}' => "[body.additionalData] Invalid input: expected record, received string",
    }.each do |body, message|
      store = FakeVerifications.new
      # No body at all: better-call reads it as undefined.
      headers = body.empty? ? { "Content-Type" => nil } : {}
      answer = social_login(store, body, headers: headers)
      assert_equal [400, validation_answer(message)], [answer.status, answer.body], body
      assert_empty store.rows
    end
    # The relogin hook spreads what additionalParams is before the schema reads it: an array's elements by their index.
    sid_server
    answer = social_login(FakeVerifications.new, '{"provider":"sid","additionalParams":[1]}', cookies: { "typle-sid-relogin" => "1" })
    assert_equal [400, validation_answer("[body.additionalParams.0] Invalid input: expected string, received number")], [answer.status, answer.body]
  end

  test "the failures of a login start" do
    with_github
    # The verification row cannot be made: generateState does not await generateGenericState, so the database's error
    # is no APIError and better-call answers 500 without a body, its headers (the state cookie) dropped.
    store = FakeVerifications.new
    store.create_error = ActiveRecord::ConnectionNotEstablished.new("database down")
    answer = social_login(store, '{"provider":"github","callbackURL":"/play"}')
    assert_equal [500, ""], [answer.status, answer.body]
    assert_nil answer.headers["location"]
    assert_empty answer.set_cookies
    assert_equal ["auth.sign-in.social"], @reports

    # Without a database Better Auth does not start.
    answer = social_login(FakeVerifications.new, '{"provider":"github"}', database: false)
    assert_equal [500, ""], [answer.status, answer.body]

    # Another origin, with a cookie: validateOrigin, after the body is read.
    evil = { "Origin" => "https://evil.example" }
    expect_auth_error(social_login(FakeVerifications.new, '{"provider":"github"}', headers: evil, cookies: { "x" => "y" }), 403,
                      '{"message":"Invalid origin","code":"INVALID_ORIGIN"}')
    expect_auth_error(social_login(FakeVerifications.new, "{", headers: evil, cookies: { "x" => "y" }), 400,
                      '{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}')
    # The body is read as better-call reads it.
    expect_auth_error(social_login(FakeVerifications.new, "provider=github", headers: { "Content-Type" => "application/x-www-form-urlencoded" }), 415,
                      '{"message":"Content-Type \"application/x-www-form-urlencoded\" is not allowed. Allowed types: application/json",' \
                      '"code":"UNSUPPORTED_MEDIA_TYPE"}')
  end

  test "without BETTER_AUTH_SECRET the login does not start" do
    with_github
    ENV.delete("BETTER_AUTH_SECRET")
    answer = social_login(FakeVerifications.new, '{"provider":"github"}')
    assert_equal [500, ""], [answer.status, answer.body]
  end
end
