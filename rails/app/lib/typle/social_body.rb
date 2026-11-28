module Typle
  # The body of POST /api/auth/sign-in/social once socialSignInBodySchema (better-auth/dist/api/routes/sign-in.mjs)
  # accepts it (socialBody and validateSocialBody of server/internal/web/auth_social.go). idToken is not here: typle-r
  # refuses it before the schema is read. additional_params are [[name, text], ...]; additional_data [[name, value], ...],
  # both in JavaScript's order (JsObject.entries). request_sign_up is nil when the body has none.
  SocialBody = Struct.new(:provider, :callback_url, :error_callback_url, :new_user_callback_url, :disable_redirect, :scopes,
                          :request_sign_up, :login_hint, :additional_params, :additional_data, keyword_init: true) do
    # socialSignInBodySchema, its fields checked in its order: callbackURL, newUserCallbackURL, errorCallbackURL,
    # provider (any string), disableRedirect, scopes, requestSignUp, loginHint, additionalParams (a record of strings
    # without RESERVED_AUTHORIZATION_PARAMS) and additionalData (a record). relogin is the before hook of sidRelogin
    # (src/server/sidLogin.ts), which runs ahead of the schema: a Sparklingstadt ID login with the relogin cookie gets
    # additionalParams {...additionalParams, prompt: "login"}. Raises the 400 VALIDATION_ERROR of a body it refuses.
    def self.validate(body, relogin)
      issues = AuthValidation.new
      return issues.check! unless issues.expect_object(body, optional: false)

      fields = body.object
      out = new(scopes: [], additional_params: [], additional_data: [])
      %w[callbackURL newUserCallbackURL errorCallbackURL].each { |name| issues.expect(fields, name, "string") }
      out.callback_url = text(fields["callbackURL"])
      out.new_user_callback_url = text(fields["newUserCallbackURL"])
      out.error_callback_url = text(fields["errorCallbackURL"])

      issues.add("provider", "Invalid input") unless fields["provider"].is_a?(String)
      out.provider = fields["provider"]

      issues.expect(fields, "disableRedirect", "boolean")
      out.disable_redirect = fields["disableRedirect"] == true

      if fields.key?("scopes")
        scopes = fields["scopes"]
        if scopes.is_a?(Array)
          scopes.each_with_index do |scope, i|
            next out.scopes << scope if scope.is_a?(String)

            issues.add("scopes.#{i}", "Invalid input: expected string, received #{AuthBody.js_type(scope)}")
          end
        else
          issues.add("scopes", "Invalid input: expected array, received #{AuthBody.js_type(scopes)}")
        end
      end

      issues.expect(fields, "requestSignUp", "boolean")
      out.request_sign_up = fields["requestSignUp"] if [true, false].include?(fields["requestSignUp"])
      issues.expect(fields, "loginHint", "string")
      out.login_hint = text(fields["loginHint"])

      params = additional_params(fields, relogin, issues)
      if params
        valid = true
        params.each do |name, value|
          next out.additional_params << [name, value] if value.is_a?(String)

          issues.add("additionalParams.#{name}", "Invalid input: expected string, received #{AuthBody.js_type(value)}")
          valid = false
        end
        if valid && params.any? { |name, _| Social::RESERVED.include?(name) }
          issues.add("additionalParams", "additionalParams cannot include reserved OAuth parameters: #{Social::RESERVED.join(", ")}")
        end
      end

      if fields.key?("additionalData")
        data = fields["additionalData"]
        if data.is_a?(Hash)
          out.additional_data = JsObject.entries(data)
        else
          issues.add("additionalData", "Invalid input: expected record, received #{AuthBody.js_type(data)}")
        end
      end
      issues.check!
      out
    end

    # The additionalParams the schema looks at, [[name, value], ...], or nil when there are none to look at (absent, or
    # not a record: an issue then).
    def self.additional_params(fields, relogin, issues)
      if relogin
        entries = JsObject.spread(fields["additionalParams"])
        at = entries.index { |name, _| name == "prompt" }
        at ? entries[at] = ["prompt", "login"] : entries << %w[prompt login]
        return entries
      end
      return nil unless fields.key?("additionalParams")

      params = fields["additionalParams"]
      return JsObject.entries(params) if params.is_a?(Hash)

      issues.add("additionalParams", "Invalid input: expected record, received #{AuthBody.js_type(params)}")
      nil
    end

    def self.text(value) = value.is_a?(String) ? value : nil
  end
end
