require "test_helper"
require_relative "../fake_http"

# Sparklingstadt ID's discovery document as genericOAuth reads it (TestSIDDiscoveryIsReadOnceItLoads and
# TestSIDDiscoveryMustHaveWhatTheLoginNeeds of server/internal/auth/oidc_test.go).
class OidcDiscoveryTest < ActiveSupport::TestCase
  setup { Typle::Oidc.clear_discoveries }

  # A server of a discovery document at /issuer/.well-known/openid-configuration; while broken it answers 500.
  def discovery_server(&document)
    broken = [false]
    server = FakeHttp.new do |request|
      if request.path != "/issuer/.well-known/openid-configuration" || broken[0]
        [500, {}, ""]
      else
        [200, { "Content-Type" => "application/json" }, document.call(server.url)]
      end
    end
    @servers << server
    [server, broken]
  end

  setup { @servers = [] }
  teardown { @servers.each(&:close) }

  test "the discovery is read once it loads" do
    server, broken = discovery_server do |base|
      %({"issuer":"#{base}/issuer","authorization_endpoint":"#{base}/authorize","token_endpoint":"#{base}/token",) +
        %("userinfo_endpoint":"#{base}/userinfo","jwks_uri":"../jwks","id_token_signing_alg_values_supported":["RS256"]})
    end

    # A provider that cannot be reached is not kept: the next login asks again.
    broken[0] = true
    assert_raises(Typle::Oidc::DiscoveryFailed) { Typle::Oidc.load_discovery("#{server.url}/issuer/") }
    broken[0] = false
    got = Typle::Oidc.load_discovery("#{server.url}/issuer//")
    assert_equal "#{server.url}/authorize", got.authorization_endpoint
    assert_equal "#{server.url}/token", got.token_endpoint
    assert_equal "#{server.url}/userinfo", got.userinfo_endpoint
    # jwks_uri is read against the discovery document's URL.
    assert_equal "#{server.url}/issuer/jwks", got.jwks_uri
    assert_equal "#{server.url}/issuer", got.issuer
    assert_equal ["RS256"], got.signing_algs

    before = server.hits
    broken[0] = true
    assert_equal "#{server.url}/issuer", Typle::Oidc.load_discovery("#{server.url}/issuer").issuer
    assert_equal before, server.hits, "a loaded discovery was fetched again"
  end

  # genericOAuth skips the provider when discovery leaves it without an authorization or token endpoint, or, as typle-r
  # requires verified ID tokens, without an issuer and jwks_uri.
  test "the discovery must have what the login needs" do
    {
      "not json" => "<html>",
      "an array" => "[]",
      "no authorization" => '{"issuer":"https://id.example","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}',
      "no token" => '{"issuer":"https://id.example","authorization_endpoint":"https://id.example/a","jwks_uri":"https://id.example/k"}',
      "no jwks" => '{"issuer":"https://id.example","authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t"}',
      "no issuer" => '{"authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}',
      "issuer no url" => '{"issuer":"id.example","authorization_endpoint":"https://id.example/a","token_endpoint":"https://id.example/t","jwks_uri":"https://id.example/k"}',
    }.each do |name, document|
      server, = discovery_server { document }
      assert_raises(Typle::Oidc::DiscoveryFailed, name) { Typle::Oidc.load_discovery("#{server.url}/issuer") }
    end
    # Nothing answers at all.
    closed = FakeHttp.new { [200, {}, ""] }
    closed.close
    assert_raises(StandardError) { Typle::Oidc.load_discovery("#{closed.url}/issuer") }
  end

  # fetch follows a redirect of the discovery document (the provider sets no discoveryHeaders).
  test "a redirect of the discovery is followed" do
    target, = discovery_server do |base|
      %({"issuer":"#{base}/issuer","authorization_endpoint":"#{base}/a","token_endpoint":"#{base}/t","jwks_uri":"#{base}/k"})
    end
    mover = FakeHttp.new { [302, { "Location" => "#{target.url}/issuer/.well-known/openid-configuration" }, ""] }
    @servers << mover
    assert_equal "#{target.url}/issuer", Typle::Oidc.load_discovery(mover.url).issuer
    assert_equal [], Typle::Oidc.load_discovery(mover.url).signing_algs
  end
end
