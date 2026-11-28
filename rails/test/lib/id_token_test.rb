require "test_helper"
require_relative "../jwt_helper"
require_relative "../fake_http"

# ID tokens checked as genericOAuth checks Sparklingstadt ID's (TestVerifyIDToken and
# TestRemoteKeysAreFetchedAgainForANewKey of server/internal/auth/oidc_test.go): verifyIdToken of
# @better-auth/core/dist/oauth2 with jose's jwtVerify and a remote key set.
class IdTokenTest < ActiveSupport::TestCase
  include JwtHelper

  NOW = Time.utc(2026, 11, 28, 12)
  ISSUER = "https://id.example".freeze

  def claims(change = {})
    base = { "iss" => ISSUER, "sub" => "abc", "aud" => "client", "iat" => NOW.to_i, "exp" => NOW.to_i + 300, "nonce" => "n",
             "email_verified" => true }
    change.each { |key, value| value.nil? ? base.delete(key) : base[key] = value }
    base
  end

  def verify(token, keys, algorithms: [], nonce: "n")
    Typle::IdToken.verify(token, keys, issuer: ISSUER, audience: "client", nonce: nonce, now: NOW, algorithms: algorithms)
  end

  # The signature by the one key of the set the token can name, the issuer, the audience, the required claims (iss, sub,
  # aud, exp, iat), exp and nbf with 30 s of tolerance, and the nonce.
  test "verify" do
    ec = new_ec_key
    rsa = new_rsa_key
    other = new_ec_key
    keys = jwks_of(jwk_of(ec, "e"), jwk_of(rsa, "r"))

    got = verify(sign_jwt(ec, { "alg" => "ES256", "kid" => "e" }, claims), keys, algorithms: ["ES256"])
    assert_equal ["abc", true], [got["sub"], got["email_verified"]]
    assert_equal "abc", verify(sign_jwt(rsa, { "alg" => "RS256", "kid" => "r" }, claims), keys)["sub"]
    # A token without a kid is checked with the one key of its type; a key without a kid serves only such a token.
    assert verify(sign_jwt(rsa, { "alg" => "RS256" }, claims), keys)
    assert verify(sign_jwt(ec, { "alg" => "ES256" }, claims), jwks_of(jwk_of(ec)))
    # An audience among several, and an exp within the tolerance, pass.
    assert verify(sign_jwt(ec, { "alg" => "ES256", "kid" => "e" }, claims("aud" => %w[x client], "exp" => NOW.to_i - 20)), keys)
    # No nonce expected: none is checked.
    assert verify(sign_jwt(ec, { "alg" => "ES256", "kid" => "e" }, claims("nonce" => nil)), keys, nonce: "")

    kid = { "alg" => "ES256", "kid" => "e" }
    es = ->(header, c) { sign_jwt(ec, header, c) }
    xy = jwk_of(ec).slice("x", "y")
    {
      "another key" => [sign_jwt(other, kid, claims), keys],
      "kid of no key" => [es.({ "alg" => "ES256", "kid" => "z" }, claims), keys],
      "kid, key without kid" => [es.(kid, claims), jwks_of(jwk_of(ec))],
      "two keys, no kid" => [es.({ "alg" => "ES256" }, claims), jwks_of(jwk_of(ec), jwk_of(other, "o"))],
      "two keys of one kid" => [es.(kid, claims), jwks_of(jwk_of(ec, "e"), jwk_of(other, "e"))],
      "key of another alg" => [es.(kid, claims), jwks_of({ "kty" => "EC", "crv" => "P-256", "kid" => "e", "alg" => "ES384" }.merge(xy))],
      "key for encryption" => [es.(kid, claims), jwks_of({ "kty" => "EC", "crv" => "P-256", "kid" => "e", "use" => "enc" }.merge(xy))],
      "key not for verifying" => [es.(kid, claims), jwks_of({ "kty" => "EC", "crv" => "P-256", "kid" => "e", "key_ops" => ["sign"] }.merge(xy))],
      "key with a bad field" => [es.(kid, claims), jwks_of({ "kty" => "EC", "crv" => "P-256", "kid" => "e", "ext" => "yes" }.merge(xy))],
      "alg not offered" => [es.(kid, claims), keys, ["RS256"]],
      "alg none" => [es.({ "alg" => "none", "kid" => "e" }, claims), keys],
      "alg HS256" => [es.({ "alg" => "HS256", "kid" => "e" }, claims), keys],
      "crit" => [es.({ "alg" => "ES256", "kid" => "e", "crit" => ["exp"] }, claims), keys],
      "another iss" => [es.(kid, claims("iss" => "https://evil.example")), keys],
      "another aud" => [es.(kid, claims("aud" => "other")), keys],
      "exp past" => [es.(kid, claims("exp" => NOW.to_i - 30)), keys],
      "exp not a number" => [es.(kid, claims("exp" => "soon")), keys],
      "nbf ahead" => [es.(kid, claims("nbf" => NOW.to_i + 31)), keys],
      "another nonce" => [es.(kid, claims("nonce" => "m")), keys],
      "no nonce" => [es.(kid, claims("nonce" => nil)), keys],
      "no sub" => [es.(kid, claims("sub" => nil)), keys],
      "no iat" => [es.(kid, claims("iat" => nil)), keys],
      "no exp" => [es.(kid, claims("exp" => nil)), keys],
      "iat not a number" => [es.(kid, claims("iat" => "now")), keys],
      "not a JWT" => ["a.b", keys],
      "payload no JSON object" => ["#{es.(kid, claims).split(".").first}.#{b64("[1]")}.x", keys],
      "an RSA key under 2048 bits" => [sign_jwt(small = OpenSSL::PKey::RSA.generate(1024), { "alg" => "RS256" }, claims), jwks_of(jwk_of(small))],
      "an ES256 signature in DER" => ["#{es.(kid, claims).rpartition(".").first}.#{b64(ec.sign("SHA256", es.(kid, claims).rpartition(".").first))}", keys],
    }.each do |name, (token, set, algorithms)|
      assert_raises(Typle::IdToken::Invalid, name) { verify(token, set, algorithms: algorithms || []) }
    end
    # A signature that is not of the token: another payload under the same signature.
    parts = es.(kid, claims).split(".")
    parts[1] = b64('{"iss":"https://id.example","sub":"xyz","aud":"client","iat":1,"exp":9999999999,"nonce":"n"}')
    assert_raises(Typle::IdToken::Invalid) { verify(parts.join("."), keys) }
  end

  # The key set is fetched from the ID server and kept 10 minutes; a token naming a key it lacks fetches it again, at
  # most once in 30 s (jose's createRemoteJWKSet).
  test "remote keys are fetched again for a new key" do
    Typle::IdToken.clear_remote
    first = new_ec_key
    second = new_ec_key
    served = [[jwk_of(first, "1")]]
    server = FakeHttp.new { [200, { "Content-Type" => "application/json" }, JSON.generate("keys" => served[0])] }
    url = "#{server.url}/jwks"
    claims = { "iss" => ISSUER, "sub" => "abc", "aud" => "client", "iat" => NOW.to_i, "exp" => NOW.to_i + 300 }
    check = lambda do |key, kid|
      Typle::IdToken.verify_remote(url, sign_jwt(key, { "alg" => "ES256", "kid" => kid }, claims), issuer: ISSUER, audience: "client",
                                                                                                    nonce: "", now: NOW, algorithms: [])
    end
    assert check.(first, "1")
    assert_equal 1, server.hits
    assert check.(first, "1")
    assert_equal 1, server.hits
    assert_equal "application/json, application/jwk-set+json", server.requests.first.headers["accept"]

    # A new key within 30 s of the fetch is not fetched.
    served[0] = [jwk_of(first, "1"), jwk_of(second, "2")]
    assert_raises(Typle::IdToken::NoMatchingKey) { check.(second, "2") }
    assert_equal 1, server.hits
    Typle::IdToken::REMOTE[url].fetched_at -= 31
    assert check.(second, "2")
    assert_equal 2, server.hits

    # A key set kept 10 minutes is fetched again; one that cannot be fetched fails the token.
    Typle::IdToken::REMOTE[url].fetched_at -= 600
    server.close
    assert_raises(StandardError) { check.(second, "2") }
  ensure
    Typle::IdToken.clear_remote
  end

  # A redirect of the key set is not followed (fetchJwks refuses one: it must be answered 200).
  test "a redirect of the key set is refused" do
    Typle::IdToken.clear_remote
    server = FakeHttp.new { [302, { "Location" => "/elsewhere" }, ""] }
    assert_raises(Typle::IdToken::Invalid) { Typle::IdToken.load_remote("#{server.url}/jwks") }
    assert_equal 1, server.hits
  ensure
    server&.close
    Typle::IdToken.clear_remote
  end
end
