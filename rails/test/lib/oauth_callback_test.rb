require "test_helper"

# What the OAuth callback reads besides the providers (server/internal/auth/callback_test.go), and the users the
# providers give (github_test.go, sid_test.go).
class OAuthCallbackTest < ActiveSupport::TestCase
  # The verification row's value read back as stateDataSchema of better-auth/dist/state.mjs reads it, and checked against
  # the state of the callback.
  test "the state is read back" do
    data = Typle::OAuthState.parse('{"from":"menu","callbackURL":"/play","codeVerifier":"v","errorURL":"/signin","newUserURL":"/new",' \
                                   '"expiresAt":1764331200000.5,"requestSignUp":true,"idTokenNonce":"n","oauthState":"s"}', "s")
    assert_equal ["/play", "v", "/signin", "/new", 1_764_331_200_000, true, "n", "s"],
                 [data.callback_url, data.code_verifier, data.error_url, data.new_user_url, data.expires_at, data.request_sign_up,
                  data.id_token_nonce, data.oauth_state]
    # Without an oauthState the state is not compared.
    assert Typle::OAuthState.parse('{"callbackURL":"/","codeVerifier":"v","expiresAt":1}', "s")
    # Another state: state_security_mismatch, with the data (its errorURL) read.
    mismatch = assert_raises(Typle::OAuthState::Mismatch) do
      Typle::OAuthState.parse('{"callbackURL":"/","codeVerifier":"v","errorURL":"/e","expiresAt":1,"oauthState":"t"}', "s")
    end
    assert_equal "/e", mismatch.data.error_url
    [
      "not json", "[]", "null",
      '{"codeVerifier":"v","expiresAt":1}',
      '{"callbackURL":"/","expiresAt":1}',
      '{"callbackURL":"/","codeVerifier":"v"}',
      '{"callbackURL":"/","codeVerifier":"v","expiresAt":"1"}',
      '{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"errorURL":null}',
      '{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"requestSignUp":"yes"}',
      '{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"idTokenNonce":5}',
      '{"callbackURL":"/","codeVerifier":"v","expiresAt":1,"oauthState":5}',
      '{"callbackURL":5,"codeVerifier":"v","expiresAt":1}',
    ].each do |value|
      assert_raises(Typle::OAuthState::Unreadable, value) { Typle::OAuthState.parse(value, "s") }
    end
  end

  # An empty errorCallbackURL or newUserCallbackURL is written as Better Auth writes it (errorURL: c.body?.errorCallbackURL);
  # the callback reads it as none. Go leaves it out.
  test "an empty errorURL is written" do
    value = Typle::OAuthState::Data.new(callback_url: "/", code_verifier: "v", error_url: "", new_user_url: "", expires_at: 1, oauth_state: "s").to_json
    assert_equal '{"callbackURL":"/","codeVerifier":"v","errorURL":"","newUserURL":"","expiresAt":1,"oauthState":"s"}', value
  end

  # appendQueryParams of @better-auth/core/utils/url, as redirectOnError adds ?error= to the error page's URL.
  test "append query params" do
    {
      "/signin" => "/signin?error=state_mismatch",
      "/signin?from=menu" => "/signin?from=menu&error=state_mismatch",
      "/signin?from=menu&" => "/signin?from=menu&error=state_mismatch",
      "http://localhost:3000/signin" => "http://localhost:3000/signin?error=state_mismatch",
      "http://localhost:3000" => "http://localhost:3000/?error=state_mismatch",
      "http://LOCALHOST:3000/a/../b#x" => "http://localhost:3000/b?error=state_mismatch#x",
      "https://example.test:443/x" => "https://example.test/x?error=state_mismatch",
      "/a/./b/../c" => "/a/c?error=state_mismatch",
      "/サイン" => "/%E3%82%B5%E3%82%A4%E3%83%B3?error=state_mismatch",
    }.each do |input, want|
      assert_equal want, Typle::OAuthCallback.append_query_params(input, [%w[error state_mismatch]]), input
    end
    assert_equal "/signin?error=access_denied&error_description=The+user+said+no+%26+left",
                 Typle::OAuthCallback.append_query_params("/signin", [%w[error access_denied], ["error_description", "The user said no & left"]])
    ["//evil.example", "/\\evil.example", "not a url"].each do |input|
      assert_raises(ArgumentError, input) { Typle::OAuthCallback.append_query_params(input, [%w[error x]]) }
    end
  end

  # The account's scope: parseScopeField of the token answer's scope, joined by commas.
  test "the token scope" do
    assert_equal "", Typle::OAuthCallback.token_scope({ "scope" => "" })
    assert_equal "", Typle::OAuthCallback.token_scope({})
    assert_equal "read:user,user:email", Typle::OAuthCallback.token_scope({ "scope" => " read:user  user:email " })
    assert_equal "openid,email", Typle::OAuthCallback.token_scope({ "scope" => [" openid", 5, "", "email"] })
    assert_equal "", Typle::OAuthCallback.token_scope([])
  end

  test "the account ID of a made-up address" do
    { "github:42@users.invalid" => "github:42", "sid:abc1@users.invalid" => "sid:abc1", "demo:shared@users.invalid" => "demo:shared",
      "github:abc42@users.invalid" => nil, "sid:ABC@users.invalid" => nil, "github:42@example.test" => nil,
      "github:42@users.invalid\n" => nil }.each do |email, id|
      id.nil? ? assert_nil(Typle::MadeUpLogins.account_id_from_email(email), email) : assert_equal(id, Typle::MadeUpLogins.account_id_from_email(email), email)
    end
  end

  # githubUser of src/server/authUser.ts, with the profile read as GitHub's /user answers it.
  test "the GitHub user" do
    {
      '{"id":42,"login":"ann","name":"  Ann Lee ","avatar_url":"https://a/1"}' => ["github:42", "Ann Lee", "https://a/1"],
      '{"id":42,"login":" ann ","name":"   ","avatar_url":"https://a/1"}' => ["github:42", "ann", "https://a/1"],
      '{"id":42,"login":"ann","name":null,"avatar_url":"https://a/1"}' => ["github:42", "ann", "https://a/1"],
      '{"id":42,"login":"ann"}' => ["github:42", "ann", ""],
      '{"id":"7","login":"ann","avatar_url":"x"}' => ["github:7", "ann", "x"],
    }.each do |body, want|
      assert_equal want, Typle::Github.user(Typle::Github.decode_profile(body)), body
    end
    profile = Typle::Github.decode_profile('{"id":42,"login":"ann"}')
    assert_equal ["42", nil], [profile.account_id, profile.avatar_url]

    # String(profile.id) is the account ID, whatever the id is.
    { '{"id":4.2e1,"login":"a"}' => "42", '{"id":true,"login":"a"}' => "true", '{"id":{},"login":"a"}' => "[object Object]",
      '{"id":[1,null,"x"],"login":"a"}' => "1,,x", '{"id":1e21,"login":"a"}' => "1e+21", '{"id":1.5e-7,"login":"a"}' => "1.5e-7",
      '{"id":0.000001,"login":"a"}' => "0.000001", '{"id":12345678901234567890,"login":"a"}' => "12345678901234567000" }.each do |body, want|
      assert_equal want, Typle::Github.decode_profile(body).account_id, body
    end

    # mapProfileToUser throws where githubUser calls trim on what is no string, as for an answer that is no object: the
    # callback fails (500).
    ['{"id":42,"name":5,"login":"ann"}', '{"id":42,"name":""}', '{"id":42,"login":7}', "[]", '"x"', "null"].each do |body|
      assert_raises(Typle::Github::ProfileThrows, body) { Typle::Github.decode_profile(body) }
    end
    # A profile without an id gives no account (unable_to_get_user_info).
    ['{"login":"ann"}', '{"id":null,"login":"ann"}', '{"id":" ","login":"ann"}'].each do |body|
      assert_raises(Typle::Github::NoAccountId, body) { Typle::Github.decode_profile(body) }
    end
  end

  # sidUser of src/server/sidLogin.ts.
  test "the Sparklingstadt ID user" do
    [
      [{ "sub" => "abc", "email_verified" => true, "name" => " Ann ", "email" => "a@x" }, ["sid:abc", "Ann"]],
      [{ "sub" => "abc", "email_verified" => true, "name" => " ", "email" => "ann@example.test" }, ["sid:abc", "ann"]],
      [{ "sub" => "abc", "email_verified" => true, "name" => 5 }, ["sid:abc", ""]],
      [{ "sub" => "a1", "email_verified" => true }, ["sid:a1", ""]],
    ].each { |claims, want| assert_equal want, Typle::Sid.user(claims), claims.inspect }
    [
      { "sub" => "abc", "email_verified" => false }, { "sub" => "abc", "email_verified" => "true" }, { "sub" => "abc" },
      { "sub" => "ABC", "email_verified" => true }, { "sub" => "a-b", "email_verified" => true }, { "sub" => "", "email_verified" => true },
      { "sub" => 5.0, "email_verified" => true }, { "email_verified" => true },
    ].each { |claims| assert_raises(Typle::Sid::Refused, claims.inspect) { Typle::Sid.user(claims) } }
    assert_equal "Basic #{Base64.strict_encode64("a+b%3A:s%26")}", Typle::Sid.basic_credentials("a b:", "s&")
  end
end
