require "test_helper"

# The OAuth state of a login as generateState makes it (server/internal/auth/state_test.go), and the authorization URL
# and the relogin cookie (social_test.go, relogin_test.go).
class OAuthStateTest < ActiveSupport::TestCase
  # generateRandomString's alphabet (a-z, 0-9, A-Z, - and _).
  RANDOM_TEXT = /\A[a-zA-Z0-9_-]+\z/

  def data(**fields) = Typle::OAuthState::Data.new(**fields)

  test "generate makes what generateState makes" do
    now = Time.at(Rational(1_790_000_000_123, 1000))
    state, made = Typle::OAuthState.generate(callback_url: "/play", error_url: "/signin", now: now)
    assert_equal 32, state.length
    assert_match RANDOM_TEXT, state
    assert_equal 128, made.code_verifier.length
    assert_match RANDOM_TEXT, made.code_verifier
    assert_equal ["/play", "/signin", state, nil, 1_790_000_000_123 + 600_000],
                 [made.callback_url, made.error_url, made.oauth_state, made.id_token_nonce, made.expires_at]
    other, = Typle::OAuthState.generate(callback_url: "/play", now: now)
    assert_not_equal state, other

    # A provider that binds its ID token to the login (Sparklingstadt ID) gets a nonce of 32 characters.
    _, with_nonce = Typle::OAuthState.generate(callback_url: "/play", nonce: true, now: now)
    assert_equal 32, with_nonce.id_token_nonce.length
    assert_match RANDOM_TEXT, with_nonce.id_token_nonce
  end

  # The verification row's value is JSON.stringify({...stateData, oauthState}): the keys in generateState's order, the
  # fields that are undefined left out.
  test "the value is written as Better Auth writes it" do
    value = data(callback_url: "/play", code_verifier: "v", error_url: "/signin", expires_at: 1_700_000_600_000, id_token_nonce: "n",
                 oauth_state: "s").to_json
    assert_equal '{"callbackURL":"/play","codeVerifier":"v","errorURL":"/signin","expiresAt":1700000600000,"idTokenNonce":"n","oauthState":"s"}', value

    value = data(callback_url: "http://localhost:3000", code_verifier: "v", new_user_url: "/new", request_sign_up: true, expires_at: 1,
                 oauth_state: "s").to_json
    assert_equal '{"callbackURL":"http://localhost:3000","codeVerifier":"v","newUserURL":"/new","expiresAt":1,"requestSignUp":true,"oauthState":"s"}', value

    # additionalData comes first ({...additionalData, callbackURL, ...}): a key of the state keeps its place with the
    # state's value, and one the state leaves undefined is dropped.
    extra = Typle::JsObject.entries(JSON.parse('{"foo":1,"callbackURL":"https://evil.example","errorURL":"https://evil.example","bar":{"a":[1]}}'))
    value = data(callback_url: "/play", code_verifier: "v", expires_at: 1, oauth_state: "s", extra: extra).to_json
    assert_equal '{"foo":1,"callbackURL":"/play","bar":{"a":[1]},"codeVerifier":"v","expiresAt":1,"oauthState":"s"}', value

    read = Typle::OAuthState.parse(value, "s")
    assert_equal ["/play", "v", "s", 1], [read.callback_url, read.code_verifier, read.oauth_state, read.expires_at]
  end

  # The members of additionalData are written as JSON.stringify writes what JSON.parse read: an object's array-index
  # keys first, numbers as Number#toString writes them, without the body's spaces. Go keeps the members' JSON as the
  # body wrote it.
  test "additionalData is written as JSON.stringify writes it" do
    body = Typle::AuthBody.parse('{"b": {"z": 1.0, "2": 2e0, "1": [1E21, -0, 0.000001, 1e-7]}, "10": "<&> ", "9": null}')
    value = data(callback_url: "/", code_verifier: "v", expires_at: 1, oauth_state: "s", extra: Typle::JsObject.entries(body.value)).to_json
    assert_equal %({"9":null,"10":"<&> ","b":{"1":[1e+21,0,0.000001,1e-7],"2":2,"z":1},"callbackURL":"/","codeVerifier":"v",) +
                 '"expiresAt":1,"oauthState":"s"}', value
  end

  test "the identifier and the cookie" do
    assert_equal "auth-state:abc", Typle::OAuthState.identifier("abc")
    assert_equal "better-auth.state=v; Max-Age=300; Path=/; HttpOnly; SameSite=Lax",
                 Typle::AuthCookies.set_cookie(Typle::OAuthState.cookie(false), "v")
    assert_equal "__Secure-better-auth.state=v; Max-Age=300; Path=/; HttpOnly; Secure; SameSite=Lax",
                 Typle::AuthCookies.set_cookie(Typle::OAuthState.cookie(true), "v")
  end

  test "the code challenge is S256" do
    # RFC 7636, appendix B.
    assert_equal "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Typle::Social.code_challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
  end

  # createAuthorizationURL's query: its parameters in its order, as URLSearchParams writes them, after the endpoint's own
  # query less the names it sets.
  test "the authorization URL is what createAuthorizationURL builds" do
    got = Typle::Social.authorization_url(
      endpoint: "https://github.com/login/oauth/authorize", client_id: "client id", state: "st",
      redirect_uri: "http://localhost:3000/api/auth/callback/github", code_verifier: "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk",
    )
    assert_equal "https://github.com/login/oauth/authorize?response_type=code&client_id=client+id&state=st" \
                 "&redirect_uri=http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fgithub" \
                 "&code_challenge_method=S256&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", got

    got = Typle::Social.authorization_url(
      endpoint: "https://id.example/authorize?tenant=a%20b&&state=old&x=1", client_id: "c", state: "st",
      scopes: %w[openid email profile], redirect_uri: "http://localhost:3000/api/auth/callback/sid", login_hint: "a@b", nonce: "n",
      code_verifier: "v",
      additional_params: [%w[x 2], %w[state ignored], %w[login_hint replaced], %w[prompt login], ["star", "*~"]],
    )
    assert_equal "https://id.example/authorize?tenant=a%20b&&response_type=code&client_id=c&state=st&scope=openid+email+profile" \
                 "&redirect_uri=http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fsid&login_hint=replaced&nonce=n" \
                 "&code_challenge_method=S256&code_challenge=#{Typle::Social.code_challenge("v")}&x=2&prompt=login&star=*%7E", got

    assert_raises(ArgumentError) { Typle::Social.authorization_url(endpoint: "not a url", client_id: "c", state: "s", redirect_uri: "r") }
  end

  test "the relogin cookies" do
    assert_equal "typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax", Typle::AuthCookies.relogin_set_cookie(false)
    assert_equal "typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", Typle::AuthCookies.relogin_expire(false)
    assert_equal "typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; Secure; SameSite=Lax", Typle::AuthCookies.relogin_set_cookie(true)
    assert_equal "typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax", Typle::AuthCookies.relogin_expire(true)
    assert Typle::AuthCookies.relogin?("a=b;  typle-sid-relogin=")
    assert_not Typle::AuthCookies.relogin?("xtyple-sid-relogin=1; typle-sid-relogin")
    assert_not Typle::AuthCookies.relogin?(nil)
  end
end
