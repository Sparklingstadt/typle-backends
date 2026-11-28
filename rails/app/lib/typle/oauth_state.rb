require "securerandom"

module Typle
  # The OAuth state of a login that went to its provider, kept as Better Auth 1.7.28 keeps it with typle-r's settings
  # (storeStateStrategy "database", the default): generateState of better-auth/dist/oauth2/state.mjs and
  # generateGenericState of better-auth/dist/state.mjs to make it, parseGenericState's stateDataSchema to read it back
  # (server/internal/auth/state.go and ParseStateData of callback.go).
  module OAuthState
    # How long a login may take at its provider: the state's expiresAt and its verification row's are 10 minutes after
    # the start (6e5 ms).
    LIFETIME = 600
    # The state cookie's maxAge.
    COOKIE_SECONDS = 300
    # generateRandomString's alphabet (createRandomStringGenerator("a-z", "0-9", "A-Z", "-_")): 64 characters, so one
    # random byte picks one character without bias.
    ALPHABET = [*"a".."z", *"0".."9", *"A".."Z", "-", "_"].join.freeze

    # The stateData of generateState with the oauthState generateGenericState adds: what the verification row holds.
    # extra are the body's additionalData members, [[name, value], ...] in JavaScript's order (JsObject.entries), spread
    # before the rest ({...additionalData, callbackURL, ...}). request_sign_up and the optional texts are nil when
    # undefined. link and serverContext are never set in typle-r (no account linking, no addOAuthServerContext).
    Data = Struct.new(:callback_url, :code_verifier, :error_url, :new_user_url, :expires_at, :request_sign_up, :id_token_nonce,
                      :oauth_state, :extra, keyword_init: true) do
      # JSON.stringify({...additionalData, callbackURL, codeVerifier, errorURL, newUserURL, link, serverContext, expiresAt,
      # requestSignUp, idTokenNonce, oauthState}): a member of additionalData of a state key keeps its place with the
      # state's value, or is dropped when the state's value is undefined (which JSON.stringify leaves out); the state's
      # other keys follow in their order.
      def to_json(*)
        members = (extra || []).map { |name, value| [name, JsObject.stringify(value)] }
        put = lambda do |name, value|
          at = members.index { |member| member.first == name }
          if value.nil?
            members.delete_at(at) if at
          elsif at
            members[at][1] = JsObject.stringify(value)
          else
            members << [name, JsObject.stringify(value)]
          end
        end
        put.("callbackURL", callback_url)
        put.("codeVerifier", code_verifier)
        # errorURL and newUserURL are the body's, written even when empty (the callback then reads them as none).
        put.("errorURL", error_url)
        put.("newUserURL", new_user_url)
        put.("link", nil)
        put.("serverContext", nil)
        put.("expiresAt", expires_at)
        put.("requestSignUp", request_sign_up)
        put.("idTokenNonce", id_token_nonce.to_s.empty? ? nil : id_token_nonce)
        put.("oauthState", oauth_state.to_s.empty? ? nil : oauth_state)
        "{#{members.map { |name, value| "#{CookieCache.js_string(name)}:#{value}" }.join(",")}}"
      end
    end

    # A row whose oauthState is not the callback's state: the StateError state_security_mismatch, answered as
    # state_mismatch at the state's own errorURL. data is the state read.
    class Mismatch < StandardError
      attr_reader :data

      def initialize(data)
        super("state mismatch: OAuth state parameter does not match stored state")
        @data = data
      end
    end

    # A value stateDataSchema does not take: the callback's internal_server_error.
    class Unreadable < StandardError; end

    module_function

    # generateRandomString(size) of better-auth/dist/crypto/random.mjs.
    def random_string(size) = SecureRandom.random_bytes(size).bytes.map { |byte| ALPHABET[byte & 63] }.join

    # The verification row's identifier of a state: getAuthStateVerificationIdentifier of @better-auth/core/utils/state.
    def identifier(state) = "auth-state:#{state}"

    # The cookie that carries the state, signed, for the callback to check it against the query: createAuthCookie
    # ("state", { maxAge: 300 }) with typle-r's attributes.
    def cookie(secure)
      AuthCookies::Cookie.new(name: "#{secure ? "__Secure-" : ""}better-auth.state", path: "/", max_age: COOKIE_SECONDS,
                              http_only: true, secure: secure, same_site: "Lax")
    end

    # generateState and generateGenericState less their writes: a state of 32 random characters, a PKCE code verifier of
    # 128, the ID token nonce of 32 when nonce (a provider that binds its ID token to the login: Sparklingstadt ID), and
    # the state's end 10 minutes after now. [state, Data]; the caller sets the signed state cookie, then stores
    # data.to_json as the verification row identifier(state).
    def generate(callback_url:, error_url: nil, new_user_url: nil, request_sign_up: nil, additional_data: [], nonce: false, now: Time.now)
      data = Data.new(
        callback_url: callback_url, code_verifier: random_string(128), error_url: error_url, new_user_url: new_user_url,
        expires_at: CookieCache.millis(now) + (LIFETIME * 1000), request_sign_up: request_sign_up,
        id_token_nonce: nonce ? random_string(32) : nil, extra: additional_data,
      )
      state = random_string(32)
      data.oauth_state = state
      [state, data]
    end

    # stateDataSchema.parse(JSON.parse(value)) of parseGenericState for the verification row of the state state:
    # callbackURL, codeVerifier and expiresAt (a number) are required, errorURL, newUserURL, oauthState and idTokenNonce
    # are strings when present, requestSignUp a boolean. Other members are let through (z.looseObject) and not kept.
    # expires_at is the floor of the number, which compares with Date.now() the same. Raises Unreadable for a value that
    # does not parse, and Mismatch when the row's oauthState is not state.
    def parse(value, state)
      fields = AuthBody.parse(value.to_s.b)&.object or raise Unreadable, "the state is not a JSON object"
      text = lambda do |name, required: false|
        raise Unreadable, "the state has no #{name}" if required && !fields.key?(name)
        raise Unreadable, "the state's #{name} is not a string" if fields.key?(name) && !fields[name].is_a?(String)

        fields[name]
      end
      data = Data.new(
        callback_url: text.("callbackURL", required: true), code_verifier: text.("codeVerifier", required: true),
        error_url: text.("errorURL"), new_user_url: text.("newUserURL"), oauth_state: text.("oauthState"),
        id_token_nonce: text.("idTokenNonce"),
      )
      expires_at = fields["expiresAt"]
      raise Unreadable, "the state's expiresAt is not a number" unless expires_at.is_a?(Numeric) && expires_at.to_f.finite?

      data.expires_at = expires_at.floor
      if fields.key?("requestSignUp")
        raise Unreadable, "the state's requestSignUp is not a boolean" unless [true, false].include?(fields["requestSignUp"])

        data.request_sign_up = fields["requestSignUp"]
      end
      raise Mismatch, data if fields.key?("oauthState") && data.oauth_state != state

      data
    end
  end
end
