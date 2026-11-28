require "openssl"
require "base64"

module Typle
  # Sparklingstadt ID's ID tokens, checked as genericOAuth checks them (getUserInfo → verifyProviderIdToken →
  # verifyIdToken of @better-auth/core/dist/oauth2/verify-id-token.mjs, which is jose's jwtVerify against
  # createRemoteJWKSet of the discovery's jwks_uri; server/internal/auth/oidc.go). Only ES256 (P-256) and RS256 (a key of
  # 2048 bits or more) are read: the algorithms an ID server of Sparklingstadt signs with, checked with OpenSSL so that
  # what is checked can be read here.
  module IdToken
    # A member of a JSON Web Key Set, as jose reads it to pick a key: its fields (nil when absent), whether key_ops was
    # there, and bad when a field has the wrong type (which makes jose skip the key).
    Jwk = Struct.new(:kty, :kid, :alg, :use, :crv, :x, :y, :n, :e, :key_ops, :bad, :fields, keyword_init: true)

    # A token that cannot be checked or does not check out.
    class Invalid < StandardError; end
    # jose's JWKSNoMatchingKey: no key of the set can check the token, for which a remote set is fetched again.
    class NoMatchingKey < Invalid; end

    # ID_TOKEN_CLOCK_TOLERANCE_SECONDS: exp, nbf and iat may be 30 s off.
    TOLERANCE = 30
    # ID_TOKEN_REQUIRED_CLAIMS.
    REQUIRED_CLAIMS = %w[iss sub aud exp iat].freeze
    # The algorithms read here, with the key type and curve each needs (jose's JWS table).
    ALGS = { "ES256" => ["EC", "P-256"], "RS256" => ["RSA", nil] }.freeze
    TEXT_FIELDS = %w[kty kid alg use crv x y n e].freeze

    # The remote key sets, as createRemoteJWKSet keeps one per provider for the instance's life: fetched when first
    # needed and again once 10 minutes old, and, for a token that names a key the set lacks, once more if the last fetch
    # is 30 s old. fetched_at is of the monotonic clock.
    CACHE_MAX_AGE = 600
    COOLDOWN = 30
    # jose's timeoutDuration: the key set is fetched within 5 s.
    JWKS_TIMEOUT = 5
    RemoteKeys = Struct.new(:keys, :fetched_at)
    REMOTE = {}
    REMOTE_LOCK = Mutex.new

    module_function

    # A key set as jose reads it (isJwkSet): an object whose keys is an array of objects. Raises Invalid otherwise.
    def parse_jwks(data)
      set, = ProviderHttp.parse_json(data)
      raise Invalid, "the JSON Web Key Set is not an object" unless set.is_a?(Hash)
      raise Invalid, "the JSON Web Key Set has no keys" unless set["keys"].is_a?(Array)

      set["keys"].map do |fields|
        raise Invalid, "a member of the JSON Web Key Set is not an object" unless fields.is_a?(Hash)

        key = Jwk.new(fields: fields, bad: false)
        TEXT_FIELDS.each do |name|
          next unless fields.key?(name)

          key.bad = true unless fields[name].is_a?(String)
          key[name] = fields[name]
        end
        key.bad = true if fields.key?("ext") && ![true, false].include?(fields["ext"])
        if fields.key?("key_ops")
          ops = fields["key_ops"]
          key.key_ops = ops.is_a?(Array) ? ops : []
          key.bad = true unless ops.is_a?(Array) && ops.all?(String) && ops.uniq.size == ops.size
        end
        key
      end
    end

    # verifyIdToken: the token's claims when it is a JWS of ES256 or RS256 (and of algorithms, when not empty: the
    # discovery's id_token_signing_alg_values_supported) signed by the one key of keys it can name, issued by issuer for
    # audience, with iss, sub, aud, exp and iat, exp not passed and nbf reached (30 s of tolerance either way), and, when
    # nonce is not empty, that nonce. Raises NoMatchingKey when no key of the set can check it, Invalid for any other
    # reason.
    def verify(token, keys, issuer:, audience:, nonce:, now:, algorithms: [])
      raise Invalid, "ID token audience is not configured" if audience.to_s.empty?

      parts = token.to_s.split(".", -1)
      raise Invalid, "the ID token is not a compact JWS" unless parts.size == 3

      header = json_object(decode(parts[0]), "header")
      raise Invalid, "the ID token has critical header parameters" if header.key?("crit")

      alg = header["alg"]
      kty, crv = ALGS[alg]
      raise Invalid, "the ID token's alg #{alg.inspect} is not allowed" if kty.nil? || (algorithms.any? && !algorithms.include?(alg))

      candidates = keys.select { |key| usable?(key, header, alg, kty, crv) }
      raise NoMatchingKey, "no key of the JSON Web Key Set matches the ID token" if candidates.empty?
      raise Invalid, "several keys of the JSON Web Key Set match the ID token" if candidates.size > 1

      check_signature(candidates.first, alg, "#{parts[0]}.#{parts[1]}", decode(parts[2]))
      claims = json_object(decode(parts[1]), "payload")
      check_claims(claims, issuer, audience, nonce, now.to_i)
      claims
    end

    # createLocalJWKSet's isUsableJWK for a token of header: a key without a bad field, for verifying (key_ops), of the
    # algorithm's type and curve, of the token's kid when it names one, of its alg when the key has one, for signatures
    # when its use is given.
    def usable?(key, header, alg, kty, crv)
      return false if key.bad || (!key.key_ops.nil? && !key.key_ops.include?("verify")) || key.kty != kty
      return false if header.key?("kid") && !(header["kid"].is_a?(String) && key.fields.key?("kid") && key.kid == header["kid"])
      return false if key.fields.key?("alg") && key.alg != alg
      return false if key.fields.key?("use") && key.use != "sig"

      crv.nil? || key.crv == crv
    end

    def check_claims(claims, issuer, audience, nonce, seconds)
      REQUIRED_CLAIMS.each { |name| raise Invalid, "the ID token has no #{name}" unless claims.key?(name) }
      raise Invalid, "the ID token's iss is not the issuer" unless claims["iss"] == issuer

      aud = claims["aud"]
      raise Invalid, "the ID token is not for this client" unless aud.is_a?(String) ? aud == audience : aud.is_a?(Array) && aud.include?(audience)
      raise Invalid, "the ID token's iat is not a number" unless number?(claims["iat"])
      if claims.key?("nbf") && !(number?(claims["nbf"]) && claims["nbf"] <= seconds + TOLERANCE)
        raise Invalid, "the ID token is not yet valid"
      end
      raise Invalid, "the ID token has expired" unless number?(claims["exp"]) && claims["exp"] > seconds - TOLERANCE
      raise Invalid, "the ID token's nonce does not match" if !nonce.to_s.empty? && claims["nonce"] != nonce
    end

    def number?(value) = value.is_a?(Numeric) && value.to_f.finite?

    # An ES256 (r and s of 32 bytes each, given to OpenSSL as the DER it verifies) or RS256 (PKCS #1 v1.5, a key of 2048
    # bits or more) signature of input.
    def check_signature(key, alg, input, signature)
      verified =
        if alg == "ES256"
          raise Invalid, "the ID token's signature is not of ES256" unless signature.bytesize == 64

          der = OpenSSL::ASN1::Sequence([OpenSSL::ASN1::Integer(OpenSSL::BN.new(signature.byteslice(0, 32), 2)),
                                         OpenSSL::ASN1::Integer(OpenSSL::BN.new(signature.byteslice(32, 32), 2))]).to_der
          ec_key(key).verify("SHA256", der, input)
        else
          rsa_key(key).verify("SHA256", signature, input)
        end
      raise Invalid, "the ID token's signature does not check out" unless verified
    rescue OpenSSL::OpenSSLError
      raise Invalid, "the ID token's signature does not check out"
    end

    # The P-256 public key of an EC JWK (an uncompressed point of x and y of 32 bytes each).
    def ec_key(key)
      x = decode(key.x.to_s)
      y = decode(key.y.to_s)
      raise Invalid, "the EC key is not of P-256" unless x.bytesize == 32 && y.bytesize == 32

      algorithm = OpenSSL::ASN1::Sequence([OpenSSL::ASN1::ObjectId("id-ecPublicKey"), OpenSSL::ASN1::ObjectId("prime256v1")])
      OpenSSL::PKey.read(OpenSSL::ASN1::Sequence([algorithm, OpenSSL::ASN1::BitString("\x04".b + x + y)]).to_der)
    end

    # The public key of an RSA JWK, of 2048 bits or more.
    def rsa_key(key)
      n = decode(key.n.to_s)
      e = decode(key.e.to_s)
      raise Invalid, "the RSA key is malformed" if n.empty? || e.empty? || e.bytesize > 4

      modulus = OpenSSL::BN.new(n, 2)
      raise Invalid, "RS256 requires a key of 2048 bits or more" if modulus.num_bits < 2048

      public_key = OpenSSL::ASN1::Sequence([OpenSSL::ASN1::Integer(modulus), OpenSSL::ASN1::Integer(OpenSSL::BN.new(e, 2))]).to_der
      algorithm = OpenSSL::ASN1::Sequence([OpenSSL::ASN1::ObjectId("rsaEncryption"), OpenSSL::ASN1::Null(nil)])
      OpenSSL::PKey.read(OpenSSL::ASN1::Sequence([algorithm, OpenSSL::ASN1::BitString(public_key)]).to_der)
    end

    # base64url without padding, strictly (RawURLEncoding). Raises Invalid otherwise.
    def decode(text)
      raise Invalid, "not base64url" unless text.match?(/\A[A-Za-z0-9_-]*\z/) && text.length % 4 != 1

      Base64.urlsafe_decode64(text)
    rescue ArgumentError
      raise Invalid, "not base64url"
    end

    def json_object(data, part)
      value, = ProviderHttp.parse_json(data)
      raise Invalid, "the ID token's #{part} is not a JSON object" unless value.is_a?(Hash)

      value
    end

    # verify with the key set of jwks_uri, kept as createRemoteJWKSet keeps it. A key set that cannot be fetched fails the
    # token, as verifyProviderIdToken turns every error into false.
    def verify_remote(jwks_uri, token, **options)
      set = REMOTE_LOCK.synchronize { REMOTE[jwks_uri] }
      set = load_remote(jwks_uri) if set.nil? || age(set) >= CACHE_MAX_AGE
      begin
        verify(token, set.keys, **options)
      rescue NoMatchingKey
        raise if age(set) < COOLDOWN

        verify(token, load_remote(jwks_uri).keys, **options)
      end
    end

    def age(set) = Process.clock_gettime(Process::CLOCK_MONOTONIC) - set.fetched_at

    # jose's fetchJwks: a GET of the key set (Accept: application/json, application/jwk-set+json) that must be answered
    # 200, without following a redirect, within 5 s, with a key set. It is kept for jwks_uri.
    def load_remote(jwks_uri)
      headers = { "Accept" => "application/json, application/jwk-set+json", "User-Agent" => "jose/v6.2.18" }
      answer = ProviderHttp.request("GET", jwks_uri, timeout: JWKS_TIMEOUT, headers: headers)
      raise Invalid, "expected 200 OK from the JSON Web Key Set HTTP response" unless answer.status == 200

      set = RemoteKeys.new(parse_jwks(answer.body), Process.clock_gettime(Process::CLOCK_MONOTONIC))
      REMOTE_LOCK.synchronize { REMOTE[jwks_uri] = set }
    end

    # Forgets every key set fetched (for the tests).
    def clear_remote = REMOTE_LOCK.synchronize { REMOTE.clear }
  end
end
