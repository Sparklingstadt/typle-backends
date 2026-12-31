require "openssl"
require "securerandom"

module Typle
  # The passwords of the email login, hashed and checked as Better Auth does (@better-auth/utils/password;
  # server/internal/password/password.go): scrypt with N 16384, r 16, p 1 and 64 bytes, written as
  # "<salt in hex>:<key in hex>". The salt goes into scrypt as its hex text, and the password in its NFKC form.
  module Password
    # A stored hash that is not of this form, for which Better Auth throws.
    class InvalidHash < StandardError; end

    module_function

    # hashPassword: the hash of password under a new random salt.
    def hash_of(password)
      salt = SecureRandom.hex(16)
      "#{salt}:#{key(password, salt)}"
    end

    # verifyPassword: whether password is the one hash was made of.
    def verify(hash, password)
      salt, want = hash.split(":")
      raise InvalidHash, "invalid password hash" if salt.to_s.empty? || want.to_s.empty?

      made = key(password, salt)
      made.bytesize == want.bytesize && OpenSSL.fixed_length_secure_compare(made, want)
    end

    def key(password, salt)
      OpenSSL::KDF.scrypt(password.unicode_normalize(:nfkc), salt: salt, N: 16_384, r: 16, p: 1, length: 64).unpack1("H*")
    end
  end
end
