module Typle
  # The GitHub login's callback, as the github provider of @better-auth/core/dist/social-providers/github.mjs answers it
  # with typle-r's settings (src/server/betterAuth.ts: disableDefaultScope, overrideUserInfoOnSignIn, and
  # mapProfileToUser from githubUser of src/server/authUser.ts; server/internal/auth/github.go).
  module Github
    # What a login reads of GitHub's /user answer. account_id is String(profile.id), the account row's account_id; name
    # and avatar_url are nil when the profile has none (an avatar_url that is no string is taken as none).
    Profile = Struct.new(:account_id, :login, :name, :avatar_url, keyword_init: true)

    # A profile githubUser throws on (it calls trim on what is no string): the callback is then answered as better-call
    # answers an error that is no APIError, 500 without a body.
    class ProfileThrows < StandardError; end
    # A profile without an id (resolveOAuthAccountKey: OAUTH_ACCOUNT_SUBJECT_INVALID): unable_to_get_user_info.
    class NoAccountId < StandardError; end
    # A /user request GitHub did not answer with 2xx (getUserInfo returns null): unable_to_get_user_info.
    class NoUser < StandardError; end

    # The token and /user requests wait at most 10 s.
    TIMEOUT = 10

    module_function

    # GitHub's /user answer read as getUserInfo and githubUser read it.
    def decode_profile(body)
      fields, = ProviderHttp.parse_json(body)
      # profile.login.trim() of what has no login (or profile.email of null) throws.
      raise ProfileThrows unless fields.is_a?(Hash)

      name = fields["name"]
      raise ProfileThrows unless name.nil? || name.is_a?(String) # profile.name?.trim() of a name that is no string

      login = fields["login"]
      raise ProfileThrows if (name.nil? || Js.trim(name).empty?) && !login.is_a?(String)

      account_id = js_string(fields["id"], fields.key?("id"))
      raise NoAccountId if Js.trim(account_id).empty? || %w[undefined null].include?(account_id)

      avatar = fields["avatar_url"]
      Profile.new(account_id: account_id, login: login.is_a?(String) ? login : "", name: name, avatar_url: avatar.is_a?(String) ? avatar : nil)
    end

    # githubUser: [id, name, image], the user github:<id>, named by the profile's name or, when that is blank, its login
    # (both trimmed), with the profile's picture ("" without one).
    def user(profile)
      name = profile.name && !Js.trim(profile.name).empty? ? Js.trim(profile.name) : Js.trim(profile.login)
      ["github:#{profile.account_id}", name, profile.avatar_url.to_s]
    end

    # The github provider's validateAuthorizationCode: a POST of the code to GitHub's token endpoint
    # (authorizationCodeRequest with client_secret_post: grant_type, code, code_verifier, redirect_uri, client_id,
    # client_secret; Accept: application/json), refusing a redirect. [access_token, scope] as the profile request sends
    # the token (String(access_token)), or nil when the code was not taken (an answer that is not 2xx, is not an object
    # or an array, or has an error; or no answer at all): invalid_code.
    def exchange_code(endpoint, client, code, code_verifier, redirect_uri)
      form = [["grant_type", "authorization_code"], ["code", code]]
      form << ["code_verifier", code_verifier] unless code_verifier.to_s.empty?
      form += [["redirect_uri", redirect_uri], ["client_id", client.id], ["client_secret", client.secret]]
      value, answered = provider_fetch(endpoint, Social.encode_form(form))
      return nil unless answered

      case value
      when Hash then value.key?("error") ? nil : [js_string(value["access_token"], value.key?("access_token")), OAuthCallback.token_scope(value)]
      when Array then ["undefined", ""]
      end
    rescue StandardError
      nil
    end

    # The github provider's getUserInfo: GitHub's /user with the access token (User-Agent: better-auth), read by
    # decode_profile. An answer that is not 2xx is NoUser; no answer at all is an error betterFetch throws (500). The
    # provider then reads /user/emails, which typle-r does not use (mapProfileToUser replaces the address): it is not
    # asked.
    def fetch_user(endpoint, access_token)
      headers = { "User-Agent" => "better-auth", "Authorization" => "Bearer #{access_token}" }
      answer = ProviderHttp.request("GET", endpoint, timeout: TIMEOUT, headers: headers)
      raise NoUser unless answer.success?
      raise ProfileThrows unless answer.json? # a text profile has no login

      decode_profile(answer.body)
    end

    # fetchRefusingRedirects (betterFetch with redirect: "manual") of a form body to a provider's token endpoint, with
    # Content-Type application/x-www-form-urlencoded and Accept application/json, and the extra headers. [value,
    # answered]: the answer as better-fetch reads it (JSON, or the text when it is not JSON), and whether it was 2xx.
    # Raises for a redirect, as for no answer.
    def provider_fetch(endpoint, body, headers = {})
      headers = { "Content-Type" => "application/x-www-form-urlencoded", "Accept" => "application/json" }.merge(headers)
      answer = ProviderHttp.request("POST", endpoint, timeout: TIMEOUT, body: body, headers: headers)
      raise "the OAuth endpoint #{endpoint} returned an HTTP redirect" if answer.redirect?

      value, parsed = answer.json? ? ProviderHttp.parse_json(answer.body) : [nil, false]
      [parsed ? value : answer.body, answer.success?]
    end

    # JavaScript's String() of a JSON value (present false: undefined).
    def js_string(value, present = true)
      return "undefined" unless present

      case value
      when nil then "null"
      when String then value
      when true, false then value.to_s
      when Integer then value.abs > Js::MAX_SAFE ? Js.number(value.to_f) : value.to_s
      when Float then value.finite? ? Js.number(value) : (value.positive? ? "Infinity" : "-Infinity")
      when Array then value.map { |item| item.nil? ? "" : js_string(item) }.join(",")
      else "[object Object]"
      end
    end
  end
end
