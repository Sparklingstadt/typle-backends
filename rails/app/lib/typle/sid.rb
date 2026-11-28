require "base64"

module Typle
  # The Sparklingstadt ID login's callback, as genericOAuth (better-auth/dist/plugins/generic-oauth/index.mjs) answers
  # it for typle-r's sidProvider (src/server/betterAuth.ts: pkce, authentication "basic", requireIdTokenVerification,
  # overrideUserInfo, getUserInfo from sidAccountInfo of src/server/sidLogin.ts; server/internal/auth/sid.go).
  module Sid
    # SUB of src/server/sidLogin.ts: the form of a sub, as the account ID sid:<sub> takes it.
    SUB = /\A[a-z0-9]{1,64}\z/

    # An ID token whose claims sidUser refuses: unable_to_get_user_info.
    class Refused < StandardError; end
    # A code the token endpoint did not take (or no answer): invalid_code.
    class CodeRefused < StandardError; end

    module_function

    # sidUser of src/server/sidLogin.ts: [id, name], the user sid:<sub> of an ID token's claims, named by its name
    # (trimmed) or, when that is blank, by its address before @. An ID whose address is not confirmed (email_verified is
    # not true), or whose sub is not of its form, is refused (Refused).
    def user(claims)
      raise Refused, "Sparklingstadt ID: the address is not confirmed" unless claims["email_verified"] == true

      sub = claims["sub"]
      raise Refused, "Sparklingstadt ID: the sub is not of its form" unless sub.is_a?(String) && SUB.match?(sub)

      name = claims["name"].is_a?(String) ? Js.trim(claims["name"]) : ""
      name = (claims["email"].is_a?(String) ? claims["email"] : "").split("@", 2).first.to_s if name.empty?
      ["sid:#{sub}", name]
    end

    # encodeBasicCredentials of @better-auth/core/dist/oauth2/basic-credentials.mjs: the client ID and secret, each
    # form-urlencoded, joined by a colon, in base64.
    def basic_credentials(id, secret)
      "Basic #{Base64.strict_encode64("#{Social.encode_form_component(id)}:#{Social.encode_form_component(secret)}")}"
    end

    # genericOAuth's validateAuthorizationCode: a POST of the code to the token endpoint (authorizationCodeRequest with
    # client_secret_basic: grant_type, code, code_verifier and redirect_uri in the body, the client in an HTTP Basic
    # Authorization header), refusing a redirect. An answer that is not 2xx, or none, is CodeRefused. [id_token, scope]:
    # the answer's id_token (nil when it has none that is a string: the ID token then gives no user) and the account's
    # scope (OAuthCallback.token_scope).
    def exchange_code(endpoint, config, code, code_verifier, redirect_uri)
      form = [["grant_type", "authorization_code"], ["code", code]]
      form << ["code_verifier", code_verifier] unless code_verifier.to_s.empty?
      form << ["redirect_uri", redirect_uri]
      value, answered = Github.provider_fetch(endpoint, Social.encode_form(form), "Authorization" => basic_credentials(config.id, config.secret))
      raise CodeRefused, "the token endpoint refused the code" unless answered
      return [nil, ""] unless value.is_a?(Hash)

      [value["id_token"].is_a?(String) ? value["id_token"] : nil, OAuthCallback.token_scope(value)]
    rescue CodeRefused
      raise
    rescue StandardError => e
      raise CodeRefused, e.message
    end
  end
end
