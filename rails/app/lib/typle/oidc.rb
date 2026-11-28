module Typle
  # Sparklingstadt ID's OpenID Connect discovery document, read as genericOAuth reads it (buildProviders and
  # fetchDiscovery of better-auth/dist/plugins/generic-oauth/index.mjs) for typle-r's sidProvider (src/server/
  # betterAuth.ts: discoveryUrl from AUTH_SID_ISSUER, requireIdTokenVerification), and the ID server's key set
  # (server/internal/auth/oidc.go).
  #
  # Better Auth reads the document when the instance starts; a provider whose discovery fails is skipped and tried again
  # by the next request that names it (retryDiscovery, with a 10 s timeout), and one that loaded is kept for the
  # instance's life. Rails reads it at the first login instead of at its start, so that it starts whether or not the ID
  # server is up, and keeps it for the process's life the same way: a failure is not kept.
  module Oidc
    # What a login needs of the discovery document. jwks_uri is resolved against the document's URL; signing_algs is
    # id_token_signing_alg_values_supported (an OpenID provider when not empty).
    Discovery = Struct.new(:authorization_endpoint, :token_endpoint, :userinfo_endpoint, :jwks_uri, :issuer, :signing_algs,
                           keyword_init: true)

    # A discovery document genericOAuth would skip its provider for.
    class DiscoveryFailed < StandardError; end

    # DISCOVERY_RETRY_TIMEOUT_MS: a request waits on discovery for at most 10 s.
    DISCOVERY_TIMEOUT = 10

    DISCOVERIES = {}
    DISCOVERY_LOCK = Mutex.new

    module_function

    # The discovery document of an issuer: `${AUTH_SID_ISSUER without trailing slashes}/.well-known/openid-configuration`.
    def discovery_url(issuer) = "#{issuer.to_s.sub(%r{/+\z}, "")}/.well-known/openid-configuration"

    # The discovery document of issuer, fetched the first time it loads and then kept. Raises (and keeps nothing) when
    # genericOAuth would skip the provider: the document cannot be fetched (no answer within 10 s, or one that is not
    # 2xx), is not a JSON object, has an issuer that is no URL, or lacks an authorization endpoint, a token endpoint, an
    # issuer or a jwks_uri (typle-r requires verified ID tokens). Redirects are followed, as fetch follows them (the
    # provider sets no discoveryHeaders).
    def load_discovery(issuer)
      at = discovery_url(issuer)
      found = DISCOVERY_LOCK.synchronize { DISCOVERIES[at] }
      return found if found

      found = fetch_discovery(at)
      DISCOVERY_LOCK.synchronize { DISCOVERIES[at] = found }
    end

    # Forgets every document loaded (for the tests).
    def clear_discoveries = DISCOVERY_LOCK.synchronize { DISCOVERIES.clear }

    def fetch_discovery(at)
      answer = ProviderHttp.request("GET", at, timeout: DISCOVERY_TIMEOUT, follow: ProviderHttp::MAX_REDIRECTS)
      raise DiscoveryFailed, "discovery #{at} answered #{answer.status}" unless answer.success?
      raise DiscoveryFailed, "discovery #{at} is #{answer.headers["content-type"]}" unless answer.json?

      document, = ProviderHttp.parse_json(answer.body)
      raise DiscoveryFailed, "discovery #{at} is not a JSON object" unless document.is_a?(Hash)

      text = ->(name) { document[name].is_a?(String) ? document[name] : "" }
      issuer = text.("issuer")
      raise DiscoveryFailed, "discovery #{at}: the issuer #{issuer.inspect} is no URL" if !issuer.empty? && !absolute_url?(issuer)
      if text.("authorization_endpoint").empty? || text.("token_endpoint").empty?
        raise DiscoveryFailed, "discovery left no usable authorization endpoint or token exchange"
      end
      if text.("jwks_uri").empty? || issuer.empty?
        raise DiscoveryFailed, "verified ID tokens need an issuer and a jwks_uri in the discovery document"
      end

      algs = document["id_token_signing_alg_values_supported"]
      Discovery.new(
        authorization_endpoint: text.("authorization_endpoint"), token_endpoint: text.("token_endpoint"),
        userinfo_endpoint: text.("userinfo_endpoint"), jwks_uri: URI.join(at, text.("jwks_uri")).to_s, issuer: issuer,
        signing_algs: algs.is_a?(Array) ? algs.grep(String) : [],
      )
    rescue URI::Error => e
      raise DiscoveryFailed, "discovery #{at}: #{e.message}"
    end

    # Whether new URL(text) would parse: a scheme and what follows it.
    def absolute_url?(text)
      uri = URI.parse(text)
      uri.scheme.present? && (uri.host.present? || uri.opaque.present? || uri.path.present?)
    rescue URI::Error
      false
    end
  end
end
