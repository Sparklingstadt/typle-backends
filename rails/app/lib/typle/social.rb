require "digest"
require "base64"

module Typle
  # The authorization URL a GitHub or Sparklingstadt ID login goes to, as createAuthorizationURL of
  # @better-auth/core/dist/oauth2/create-authorization-url.mjs builds it for the github provider
  # (@better-auth/core/dist/social-providers/github.mjs) and for genericOAuth's provider (better-auth/dist/plugins/
  # generic-oauth/index.mjs) with typle-r's settings (src/server/betterAuth.ts; server/internal/auth/social.go).
  module Social
    # The providers' ids, which name their callbacks (/api/auth/callback/<id>). sid is SID_PROVIDER_ID of
    # src/server/sidLogin.ts.
    GITHUB = "github".freeze
    SID = "sid".freeze

    # The Sparklingstadt ID login's scopes (sidProvider in src/server/betterAuth.ts). GitHub has none
    # (disableDefaultScope).
    SID_SCOPES = %w[openid email profile].freeze

    # RESERVED_AUTHORIZATION_PARAMS: names additionalParams may not set.
    RESERVED = %w[state client_id redirect_uri response_type code_challenge code_challenge_method nonce scope].freeze

    # GitHub's endpoints (the github provider's). The tests point them at a fake GitHub.
    GithubEndpoints = Struct.new(:authorize, :token, :user, keyword_init: true)
    GITHUB_ENDPOINTS = GithubEndpoints.new(
      authorize: "https://github.com/login/oauth/authorize", token: "https://github.com/login/oauth/access_token",
      user: "https://api.github.com/user",
    ).freeze

    class << self
      # The GitHub endpoints in use: GITHUB_ENDPOINTS unless a test set others.
      attr_writer :github_endpoints

      def github_endpoints = @github_endpoints || GITHUB_ENDPOINTS
    end

    module_function

    # The redirect_uri of a provider: `${ctx.context.baseURL}/callback/<id>`, the context's base URL being AUTH_URL's
    # origin with the base path /api/auth.
    def callback_url(origin, provider) = "#{origin.to_s.sub(%r{/+\z}, "")}/api/auth/callback/#{provider}"

    # The PKCE S256 challenge of a code verifier (generateCodeChallenge of @better-auth/core/dist/oauth2/utils.mjs):
    # base64url of its SHA-256, without padding.
    def code_challenge(verifier) = Base64.urlsafe_encode64(Digest::SHA256.digest(verifier), padding: false)

    # createAuthorizationURL: response_type=code, client_id, state, scope (joined by spaces, not sent when there is
    # none), redirect_uri, login_hint, nonce, code_challenge_method=S256 and code_challenge, then the additional
    # parameters ([[name, value], ...]), each set as URLSearchParams.set sets it (a name already there keeps its place and
    # takes the new value), those of RESERVED skipped. They are added to the endpoint's own query as withQueryParams does:
    # its pairs of a name set here are dropped, the rest kept as they were written. Raises ArgumentError for an endpoint
    # that is no absolute URL (new URL() throws a TypeError).
    def authorization_url(endpoint:, client_id:, state:, redirect_uri:, scopes: [], login_hint: nil, nonce: nil, code_verifier: nil,
                          additional_params: [])
      base, query, fragment = split_url(endpoint)
      params = {}
      params["response_type"] = "code"
      params["client_id"] = client_id
      params["state"] = state
      params["scope"] = scopes.join(" ") unless scopes.empty?
      params["redirect_uri"] = redirect_uri
      params["login_hint"] = login_hint unless login_hint.to_s.empty?
      params["nonce"] = nonce unless nonce.to_s.empty?
      unless code_verifier.to_s.empty?
        params["code_challenge_method"] = "S256"
        params["code_challenge"] = code_challenge(code_verifier)
      end
      additional_params.each { |name, value| params[name] = value unless RESERVED.include?(name) }

      pairs = query.nil? || query.empty? ? [] : query.split("&", -1)
      kept = pairs.select { |pair| pair.empty? || !params.key?(AuthBody.decode_form_component(pair.split("=", 2).first)) }
      kept << encode_form(params.to_a)
      "#{base}?#{kept.join("&")}#{fragment}"
    end

    # The endpoint without its query and fragment, its query (nil when none) and its fragment (with its #, or "").
    def split_url(endpoint)
      uri = URI.parse(endpoint.to_s)
      raise ArgumentError, "the authorization endpoint is not an absolute URL" unless uri.absolute? && uri.host.present?

      rest, hash, fragment = endpoint.partition("#")
      base, question, query = rest.partition("?")
      [base, question.empty? ? nil : query, hash.empty? ? "" : "##{fragment}"]
    rescue URI::Error
      raise ArgumentError, "the authorization endpoint is not an absolute URL"
    end

    # A query as URLSearchParams writes it: name=value pairs joined by &.
    def encode_form(params) = params.map { |name, value| "#{encode_form_component(name)}=#{encode_form_component(value)}" }.join("&")

    # The application/x-www-form-urlencoded serializer URLSearchParams writes with: every byte of the UTF-8 but A-Z a-z
    # 0-9 * - . _ percent-encoded, and a space written as +.
    def encode_form_component(text)
      text.to_s.b.gsub(/[^A-Za-z0-9*\-._ ]/n) { |byte| format("%%%02X", byte.ord) }.tr(" ", "+").force_encoding(Encoding::UTF_8)
    end
  end
end
