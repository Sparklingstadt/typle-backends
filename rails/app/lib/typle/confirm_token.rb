require "base64"
require "openssl"

module Typle
  # The JWT of the link that confirms an address (better-auth/dist/crypto/jwt.mjs; server/internal/auth/email.go).
  module ConfirmToken
    HEADER = '{"alg":"HS256"}'.freeze

    module_function

    # createEmailVerificationToken for the account user_id.
    def make(secret, email, user_id, now)
      issued = now.to_i
      payload = %({"email":#{CookieCache.js_string(email)},"userId":#{CookieCache.js_string(user_id)},"iat":#{issued},"exp":#{issued + EmailLogin::CONFIRM_SECONDS}})
      signed = "#{encode(HEADER)}.#{encode(payload)}"
      "#{signed}.#{encode(mac(signed, secret))}"
    end

    # verifyJWT and confirmEmail's reading of its claims: [email, user_id] of a token signed under secret that has not ended
    # at now, or nil. A token to change an address (updateTo) is none.
    def read(token, secret, now)
      parts = token.split(".", -1)
      return nil unless parts.size == 3 && !secret.empty?

      signature, want = decode(parts[2]), mac(parts.first(2).join("."), secret)
      return nil unless signature && signature.bytesize == want.bytesize && OpenSSL.fixed_length_secure_compare(signature, want)

      header, claims = parts.first(2).map { |part| AuthBody.parse(decode(part).to_s)&.object }
      return nil unless header && claims && header["alg"] == "HS256" && !claims.key?("updateTo")
      # jose holds a token to its times only when it has them.
      return nil if claims.key?("exp") && !(claims["exp"].is_a?(Numeric) && claims["exp"] > now.to_i)
      return nil if claims.key?("nbf") && !(claims["nbf"].is_a?(Numeric) && claims["nbf"] <= now.to_i)

      found = claims.values_at("email", "userId")
      found if found.all?(String)
    end

    def mac(signed, secret) = OpenSSL::HMAC.digest("SHA256", secret, signed)

    def encode(bytes) = Base64.urlsafe_encode64(bytes, padding: false)

    def decode(text)
      Base64.urlsafe_decode64(text)
    rescue ArgumentError
      nil
    end
  end
end
