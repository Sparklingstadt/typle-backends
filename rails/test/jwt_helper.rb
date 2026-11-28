require "openssl"
require "base64"

# The tests' JSON Web Tokens (server/internal/auth/jwt_helpers_test.go): signed with a P-256 key (ES256) or an RSA key
# (RS256), as an ID server signs them, with keys OpenSSL makes for the test.
module JwtHelper
  module_function

  def new_ec_key = OpenSSL::PKey::EC.generate("prime256v1")

  def new_rsa_key = OpenSSL::PKey::RSA.generate(2048)

  def b64(data) = Base64.urlsafe_encode64(data, padding: false)

  # The public JWK of key, with kid when not empty.
  def jwk_of(key, kid = "")
    jwk =
      if key.is_a?(OpenSSL::PKey::EC)
        point = key.public_key.to_bn(:uncompressed).to_s(2)
        { "kty" => "EC", "crv" => "P-256", "x" => b64(point.byteslice(1, 32)), "y" => b64(point.byteslice(33, 32)) }
      else
        { "kty" => "RSA", "n" => b64(key.n.to_s(2)), "e" => b64(key.e.to_s(2)) }
      end
    jwk["kid"] = kid unless kid.empty?
    jwk
  end

  def jwks_of(*jwks) = Typle::IdToken.parse_jwks(JSON.generate("keys" => jwks))

  # claims signed with key under header (alg and kid set in it by the caller). An ES256 signature is r‖s, 32 bytes
  # each, as JWS writes it (OpenSSL signs in DER).
  def sign_jwt(key, header, claims)
    input = "#{b64(JSON.generate(header))}.#{b64(JSON.generate(claims))}"
    signature =
      if key.is_a?(OpenSSL::PKey::EC)
        OpenSSL::ASN1.decode(key.sign("SHA256", input)).value.map { |n| n.value.to_s(2).rjust(32, "\0".b) }.join
      else
        key.sign("SHA256", input)
      end
    "#{input}.#{b64(signature)}"
  end
end
