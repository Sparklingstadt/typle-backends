require "test_helper"
require_relative "../auth_helper"
require_relative "../fake_http"
require_relative "../jwt_helper"
require_relative "../fake_providers"

# GET /api/auth/callback/github and /api/auth/callback/sid as server/internal/web/auth_callback_test.go checks them,
# against the test database (the rows they make are the point) and fake providers: a GitHub whose token endpoint and
# /user answer what the test sets, and a Sparklingstadt ID like tests/e2e/fakeSid.cjs of typle-r (FakeProviders).
class AuthCallbackTest < ActiveSupport::TestCase
  include AuthHelper
  include JwtHelper
  include FakeProviders

  SIGNIN_PAGE = "#{BASE}/signin".freeze
  STATE_EXPIRED = "better-auth.state=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax".freeze

  setup do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    @now = Time.at(Rational((Time.now.to_r * 1000).floor, 1000)).utc
    @servers = []
    @users = []
    @states = []
    Typle::IdToken.clear_remote
  end

  teardown do
    @servers&.each(&:close)
    AuthUser.where(id: @users).delete_all if @users
    @states&.each { |state| AuthVerification.delete_identifier(Typle::OAuthState.identifier(state)) }
    Typle::Social.github_endpoints = nil
    Typle::IdToken.clear_remote
  end

  def at_now(&) = travel_to(@now, with_usec: true, &)

  def advance(seconds) = @now += seconds

  # The user id, deleted (with its accounts and sessions) when the test ends.
  def user(id)
    @users << id
    id
  end

  def user_row(id) = AuthUser.where(id: id).pick(:name, :email, :email_verified, :image)

  # The user of an account row, how many of its token columns are not NULL, and its scope.
  def account(provider, account_id)
    AuthAccount.where(provider_id: provider, account_id: account_id)
      .pick(:user_id, Arel.sql("num_nonnulls(access_token, refresh_token, id_token, access_token_expires_at, refresh_token_expires_at)"), :scope)
  end

  def sessions(user_id) = AuthSession.where(user_id: user_id).count

  def verifications(state) = AuthVerification.where(identifier: Typle::OAuthState.identifier(state)).count

  # A login started with sign-in/social: its state, the signed state cookie, and the provider's query.
  Login = Struct.new(:state, :cookie, :query)

  def start(body)
    answer = at_now { auth_request("POST", "sign-in/social", body: body, headers: { "Content-Type" => "application/json" }) }
    assert_equal 200, answer.status, answer.body
    query = URI.decode_www_form(URI.parse(answer.headers["location"]).query).to_h
    @states << query["state"]
    cookie = answer.set_cookies("better-auth.state").first.delete_prefix("better-auth.state=").split(";").first
    Login.new(query["state"], cookie, query)
  end

  # The provider sending the browser back: GET /api/auth/callback/<provider>?<query>, with the state cookie of login
  # (when given) and the other cookies.
  def back(provider, query, login = nil, cookies = {})
    all = login ? { "better-auth.state" => login.cookie } : {}
    all.update(cookies)
    at_now { auth_request("GET", "callback/#{provider}?#{query}", cookies: all.empty? ? nil : all) }
  end

  # A 302 to location with an empty JSON body, as better-call answers c.redirect, and the Set-Cookie values in their
  # order when given.
  def expect_redirect(answer, location, cookies = nil)
    assert_equal [302, location, "", "application/json"], [answer.status, answer.headers["location"], answer.body, answer.headers["content-type"]]
    assert_equal cookies, answer.set_cookies if cookies
  end

  # The cookies of a login that went through (the state cookie removed, then the session's); the cache's payload.
  def expect_signed_in(answer, location, user_id)
    expect_redirect(answer, location)
    got = answer.set_cookies
    assert_equal STATE_EXPIRED, got[0]
    assert got[1].start_with?("#{TOKEN_COOKIE}=") && got[1].end_with?("; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax"), got.inspect
    assert got[2].start_with?("#{DATA_COOKIE}="), got.inspect
    payload = Typle::CookieCache.decode(got[2].delete_prefix("#{DATA_COOKIE}=").split(";").first, SECRET, Time.now)
    assert_equal [user_id, user_id], [payload.user.id, payload.session.user_id]
    assert_equal payload.session.token, Typle::Sessions.token(got[1].delete_prefix("#{TOKEN_COOKIE}=").split(";").first, SECRET)
    payload
  end

  test "a GitHub callback makes the user without the address" do
    github = fake_github
    id = random_github_id
    user_id = user("github:#{id}")
    github.profile = %({"id":#{id},"login":"ann","name":"","avatar_url":"https://a/1","email":"ann@example.test"})

    login = start('{"provider":"github","callbackURL":"/play","errorCallbackURL":"/signin"}')
    payload = expect_signed_in(back("github", "code=c1&state=#{login.state}", login), "/play", user_id)
    assert_equal ["ann", "#{user_id}@users.invalid"], [payload.user.name, payload.user.email]

    # The code went to GitHub as authorizationCodeRequest sends it, with the verifier of the login's challenge.
    assert_equal 1, github.token_requests.size
    token_request = github.token_requests.first
    verifier = URI.decode_www_form(token_request.body).to_h["code_verifier"]
    assert_equal login.query["code_challenge"], Typle::Social.code_challenge(verifier)
    assert_equal "grant_type=authorization_code&code=c1&code_verifier=#{verifier}&redirect_uri=#{CGI.escape("#{BASE}/api/auth/callback/github")}" \
                 "&client_id=github-client&client_secret=github-secret", token_request.body
    assert_equal ["application/json", "application/x-www-form-urlencoded"], token_request.headers.values_at("accept", "content-type")
    assert_equal [["Bearer gho_t", "better-auth"]], github.user_requests.map { |r| r.headers.values_at("authorization", "user-agent") }

    # The user: its ID from GitHub's, the address made up from it (GitHub's is not read), named by the login.
    assert_equal ["ann", "#{user_id}@users.invalid", true, "https://a/1"], user_row(user_id)
    assert_equal [user_id, 0, ""], account("github", id)
    assert_equal [1, 0], [sessions(user_id), verifications(login.state)]
    assert_equal @now + (30 * 24 * 3600), AuthSession.where(user_id: user_id).pick(:expires_at)
  end

  test "a GitHub callback updates the name but not the address" do
    github = fake_github
    id = random_github_id
    user_id = user("github:#{id}")
    github.profile = %({"id":#{id},"login":"ann","name":"Ann","avatar_url":"https://a/1"})
    start_body = '{"provider":"github","callbackURL":"/play","newUserCallbackURL":"/welcome"}'

    # A new user goes to newUserCallbackURL, a known one to callbackURL.
    login = start(start_body)
    expect_signed_in(back("github", "code=c&state=#{login.state}", login), "/welcome", user_id)
    github.profile = %({"id":#{id},"login":"ann","name":" Ann Lee ","avatar_url":"https://a/2"})
    AuthUser.where(id: user_id).update_all(updated_at: Time.now - 86_400)
    login = start(start_body)
    payload = expect_signed_in(back("github", "code=c&state=#{login.state}", login), "/play", user_id)
    assert_equal ["Ann Lee", "https://a/2"], [payload.user.name, payload.user.image]
    assert_equal ["Ann Lee", "#{user_id}@users.invalid", true, "https://a/2"], user_row(user_id)
    assert_operator AuthUser.where(id: user_id).pick(:updated_at), :>, Time.now - 60
    assert_equal [user_id, 0], account("github", id).first(2)
    assert_equal 2, sessions(user_id)
  end

  test "the callback checks the state" do
    github = fake_github
    id = random_github_id
    user_id = user("github:#{id}")
    github.profile = %({"id":#{id},"login":"ann","avatar_url":"https://a/1"})
    start_body = '{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}'

    # No state: the error page of onAPIError (AUTH_URL's /signin). Nor a state that is no verification row.
    expect_redirect(back("github", "code=c"), "#{SIGNIN_PAGE}?error=state_not_found", [])
    expect_redirect(back("github", "code=c&state="), "#{SIGNIN_PAGE}?error=state_not_found")
    expect_redirect(back("github", "code=c&state=nothing"), "#{SIGNIN_PAGE}?error=state_mismatch")
    # A query the schema refuses (a name twice).
    expect_redirect(back("github", "code=c&code=d&state=x"), "#{SIGNIN_PAGE}?error=invalid_callback_request")

    # Without the state cookie, or with another one, the state's errorURL; the row stays for the browser that has the
    # cookie (Better Auth deletes it only once the cookie checks out).
    login = start(start_body)
    expect_redirect(back("github", "code=c&state=#{login.state}"), "/oops?error=state_mismatch", [])
    expect_redirect(back("github", "code=c&state=#{login.state}", Login.new(nil, Typle::Sessions.sign("another", SECRET))),
                    "/oops?error=state_mismatch", [])
    expect_redirect(back("github", "code=c&state=#{login.state}", Login.new(nil, login.state)), "/oops?error=state_mismatch", [])
    assert_equal [1, 0], [verifications(login.state), sessions(user_id)]
    expect_signed_in(back("github", "code=c&state=#{login.state}", login), "/play", user_id)
    # Once: the same state again is no row.
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "#{SIGNIN_PAGE}?error=state_mismatch", [])

    # 10 minutes later the state has ended: its row and cookie go, and the login fails.
    login = start(start_body)
    advance(11 * 60)
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "/oops?error=state_mismatch", [STATE_EXPIRED])
    assert_equal [0, 1], [verifications(login.state), sessions(user_id)]

    # The provider's error, with its description; then a callback without a code. Each takes its state.
    login = start(start_body)
    expect_redirect(back("github", "state=#{login.state}&error=access_denied&error_description=The+user+said+no", login),
                    "/oops?error=access_denied&error_description=The+user+said+no", [STATE_EXPIRED])
    login = start(start_body)
    expect_redirect(back("github", "state=#{login.state}", login), "/oops?error=no_code", [STATE_EXPIRED])
    assert_equal 0, verifications(login.state)
    # Without an errorCallbackURL (or with an empty one) the error page is onAPIError's.
    login = start('{"provider":"github","callbackURL":"/play"}')
    expect_redirect(back("github", "state=#{login.state}", login), "#{SIGNIN_PAGE}?error=no_code", [STATE_EXPIRED])
    login = start('{"provider":"github","callbackURL":"/play","errorCallbackURL":""}')
    expect_redirect(back("github", "state=#{login.state}", login), "#{SIGNIN_PAGE}?error=no_code", [STATE_EXPIRED])

    # GitHub refuses the code (it answers 200 with an error, or not 2xx): invalid_code. It does not answer the profile:
    # unable_to_get_user_info.
    github.token_answer = '{"error":"bad_verification_code"}'
    login = start(start_body)
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "/oops?error=invalid_code", [STATE_EXPIRED])
    github.token_answer = '{"access_token":"t"}'
    github.token_status = 500
    login = start(start_body)
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "/oops?error=invalid_code", [STATE_EXPIRED])
    github.token_status = 200
    github.user_status = 401
    login = start(start_body)
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "/oops?error=unable_to_get_user_info", [STATE_EXPIRED])
    # A profile githubUser throws on: 500 without a body.
    github.user_status = 200
    github.profile = %({"id":#{id},"name":5})
    login = start(start_body)
    answer = back("github", "code=c&state=#{login.state}", login)
    assert_equal [500, "", []], [answer.status, answer.body, answer.set_cookies]
    assert_equal 1, sessions(user_id)

    # A provider that is not configured is found only after the state is read.
    login = start(start_body)
    ENV.delete("AUTH_GITHUB_ID")
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "/oops?error=oauth_provider_not_found", [STATE_EXPIRED])
  end

  # A user with the address of the login's account but no account row (made otherwise) is not linked to it
  # (accountLinking is off): account_not_linked, and nothing is made.
  test "the callback does not link an existing user" do
    github = fake_github
    id = random_github_id
    user_id = user("github:#{id}")
    AuthUser.create_row(Typle::CookieCache::UserRow.new(id: user_id, name: "Old", email: "#{user_id}@users.invalid", email_verified: true))
    github.profile = %({"id":#{id},"login":"ann"})
    login = start('{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}')
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "/oops?error=account_not_linked", [STATE_EXPIRED])
    assert_nil account("github", id)
    assert_equal 0, sessions(user_id)
    # A GitHub id that makes no account ID (typle-r's user-create hook throws): unable_to_create_user.
    github.profile = %({"id":"abc#{id}","login":"ann"})
    login = start('{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}')
    expect_redirect(back("github", "code=c&state=#{login.state}", login), "/oops?error=unable_to_create_user", [STATE_EXPIRED])
    assert_nil account("github", "abc#{id}")
  end

  # A Sparklingstadt ID login as typle-r's E2E makes it, coming back from the fake with its code and iss.
  def sid_login(sid, cookies = {})
    login = start('{"provider":"sid","callbackURL":"/home","errorCallbackURL":"/signin"}')
    sid.expect(login.query)
    back("sid", "code=good&state=#{login.state}&iss=#{CGI.escape(sid.url)}", login, cookies)
  end

  test "a Sparklingstadt ID callback makes sid:<sub>" do
    sid = fake_sid
    sub = random_sub
    user_id = user("sid:#{sub}")
    sid.identity = { "sub" => sub, "email" => "#{sub}@example.test", "email_verified" => true, "name" => "Ann" }

    payload = expect_signed_in(sid_login(sid), "/home", user_id)
    assert_equal ["Ann", nil], [payload.user.name, payload.user.image]
    # The client is in HTTP Basic, not in the body.
    form = sid.token_requests.first.body
    verifier = URI.decode_www_form(form).to_h["code_verifier"]
    assert_equal "grant_type=authorization_code&code=good&code_verifier=#{verifier}&redirect_uri=#{CGI.escape("#{BASE}/api/auth/callback/sid")}", form
    # The real address is not kept: the user has the one made up from its ID, and no image.
    assert_equal ["Ann", "#{user_id}@users.invalid", true, nil], user_row(user_id)
    assert_equal [user_id, 0], account("sid", sub).first(2)
    assert_equal 1, sessions(user_id)

    # A blank name: sidUser names it after the address, which the user's name then follows.
    sid.identity["name"] = " "
    expect_signed_in(sid_login(sid), "/home", user_id)
    assert_equal sub, user_row(user_id).first
  end

  test "a Sparklingstadt ID callback of a linked sub opens that user" do
    sid = fake_sid
    sub = random_sub
    linked = user("github:#{random_github_id}")
    user("sid:#{sub}")
    # As migration 0043 imports the owner: no name yet.
    AuthUser.create_row(Typle::CookieCache::UserRow.new(id: linked, name: "", email: "#{linked}@users.invalid", email_verified: true))
    AuthAccount.create_row(linked, "github", linked.delete_prefix("github:"), nil)
    AuthAccount.create_row(linked, "sid", sub, nil)
    sid.identity = { "sub" => sub, "email" => "#{sub}@example.test", "email_verified" => true, "name" => "Ann" }

    expect_signed_in(sid_login(sid), "/home", linked)
    assert_equal ["Ann", "#{linked}@users.invalid", true], user_row(linked).first(3)
    assert_equal 0, account("sid", sub)[1]
    assert_nil user_row("sid:#{sub}"), "sid:<sub> was made"
  end

  test "a Sparklingstadt ID callback refuses bad ID tokens" do
    sid = fake_sid
    sub = random_sub
    user_id = user("sid:#{sub}")
    sid.identity = { "sub" => sub, "email" => "#{sub}@example.test", "email_verified" => true, "name" => "Ann" }
    other = new_ec_key

    {
      "signed by another key" => [other, nil],
      "another iss" => [nil, ->(c) { c["iss"] = "https://evil.example" }],
      "another aud" => [nil, ->(c) { c["aud"] = "other-client" }],
      "exp passed" => [nil, ->(c) { c["exp"] = Time.now.to_i - 60 }],
      "another nonce" => [nil, ->(c) { c["nonce"] = "another" }],
      "no ID token" => [nil, ->(c) { c.clear }],
      "address not confirmed" => [nil, ->(c) { c["email_verified"] = false }],
      "sub of another form" => [nil, ->(c) { c["sub"] = "Not-A-Sub" }],
    }.each do |name, (signer, change)|
      sid.signer = signer || sid.key
      sid.change = change
      # A refused login keeps the relogin cookie.
      expect_redirect(sid_login(sid, { "typle-sid-relogin" => "1" }), "/signin?error=unable_to_get_user_info", [STATE_EXPIRED])
      assert_nil user_row(user_id), name
      assert_nil account("sid", sub), name
      assert_equal 0, sessions(user_id), name
    end

    # The iss the ID server sends back must be its issuer (RFC 9207); the code is not even exchanged.
    sid.signer = sid.key
    sid.change = nil
    sid.token_requests.clear
    login = start('{"provider":"sid","callbackURL":"/home","errorCallbackURL":"/signin"}')
    sid.expect(login.query)
    expect_redirect(back("sid", "code=good&state=#{login.state}&iss=https%3A%2F%2Fevil.example", login), "/signin?error=issuer_mismatch",
                    [STATE_EXPIRED])
    # A code the ID server refuses: invalid_code.
    login = start('{"provider":"sid","callbackURL":"/home","errorCallbackURL":"/signin"}')
    sid.expect(login.query)
    expect_redirect(back("sid", "code=bad&state=#{login.state}", login), "/signin?error=invalid_code", [STATE_EXPIRED])
    assert_equal [1, 0], [sid.token_requests.size, sessions(user_id)]
  end

  test "a Sparklingstadt ID callback removes the relogin cookie" do
    sid = fake_sid
    sub = random_sub
    user_id = user("sid:#{sub}")
    sid.identity = { "sub" => sub, "email" => "#{sub}@example.test", "email_verified" => true, "name" => "Ann" }

    answer = sid_login(sid, { "typle-sid-relogin" => "1" })
    expect_signed_in(answer, "/home", user_id)
    assert_equal "typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", answer.set_cookies.last
    # Without the cookie nothing is removed.
    answer = sid_login(sid)
    expect_signed_in(answer, "/home", user_id)
    assert_empty answer.set_cookies("typle-sid-relogin")
  end

  # The callback needs Better Auth started and a database; a GET by another method is no callback.
  test "the callback without a secret or a database" do
    ENV.delete("BETTER_AUTH_SECRET")
    assert_equal [500, ""], back("github", "code=c&state=s").then { |a| [a.status, a.body] }
    ENV["BETTER_AUTH_SECRET"] = SECRET
    Typle::DatabaseUrl.stub(:configured?, false) do
      assert_equal [500, ""], back("github", "code=c&state=s").then { |a| [a.status, a.body] }
    end
    assert_equal 404, at_now { auth_request("POST", "callback/github?code=c&state=s") }.status
  end
end
