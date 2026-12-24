# POST /api/auth/sign-in/social (server/internal/web/auth_social.go): signInSocial of better-auth/dist/api/routes/
# sign-in.mjs for typle-r's one provider, GitHub (github, when AUTH_GITHUB_ID and AUTH_GITHUB_SECRET are set).
module Auth
  class SocialController < BaseController
    PROVIDER_NOT_FOUND = ["Provider not found", "PROVIDER_NOT_FOUND"].freeze

    # In Better Auth's order:
    #
    # - the body is read and originCheckMiddleware checks the origin and the redirects (auth_post);
    # - the before hook of authPaths (src/server/authPaths.ts) refuses a body with an idToken (400);
    # - the body schema (400 VALIDATION_ERROR);
    # - a provider that is not configured is 404 PROVIDER_NOT_FOUND;
    # - the state is made (Typle::OAuthState.generate): the signed state cookie, then its verification row (a database
    #   that fails is 500 without a body or any cookie, as better-call answers an error that is no APIError);
    # - the answer is { url, redirect } with the provider's authorization URL, also in Location unless disableRedirect.
    def create
      return unless auth_ready?
      # Without a database Better Auth (prismaAdapter) does not start either.
      bodiless { raise "no database to keep the login's state in" } unless Typle::DatabaseUrl.configured?

      body = auth_post
      fields = body.object || {}
      raise Typle::ApiError.new(400, "A login starts at the provider") if fields.key?("idToken")

      input = Typle::SocialBody.validate(body)
      settings = login_settings
      raise Typle::ApiError.new(404, *PROVIDER_NOT_FOUND) unless input.provider == Typle::Social::GITHUB && settings.github

      now = Time.now
      state, data = Typle::OAuthState.generate(
        # c.body?.callbackURL || c.context.options.baseURL
        callback_url: input.callback_url.to_s.empty? ? settings.origin : input.callback_url, error_url: input.error_callback_url,
        new_user_url: input.new_user_callback_url, request_sign_up: input.request_sign_up, additional_data: input.additional_data,
        now: now,
      )
      set_auth_cookie(Typle::AuthCookies.set_cookie(Typle::OAuthState.cookie(settings.secure), Typle::Sessions.sign(state, settings.secret)))
      # generateState returns generateGenericState's promise without awaiting it, so its try/catch never turns the
      # database's error into the APIError "Unable to create verification": the error is no APIError, and better-call's
      # router answers 500 without a body, dropping the headers (the state cookie with them).
      bodiless { AuthVerification.create_row(Typle::OAuthState.identifier(state), data.to_json, now + Typle::OAuthState::LIFETIME) }

      # new URL() of a bad endpoint throws a TypeError, which is no APIError: 500 without a body.
      location = bodiless do
        Typle::Social.authorization_url(
          endpoint: Typle::Social.github_endpoints.authorize, client_id: settings.github.id, state: state,
          # disableDefaultScope: only the scopes the body asks for.
          scopes: input.scopes, redirect_uri: Typle::Social.callback_url(settings.origin, input.provider),
          login_hint: input.login_hint, code_verifier: data.code_verifier, additional_params: input.additional_params,
        )
      end
      response.headers["Location"] = location unless input.disable_redirect
      answer_auth(200, %({"url":#{Typle::CookieCache.js_string(location)},"redirect":#{!input.disable_redirect}}))
    end

    private

    # Runs the block; a failure in it is reported as auth.sign-in.social and answered with a 500 without a body or cookies.
    def bodiless
      yield
    rescue StandardError => e
      Typle::Report.failure(request, e, "auth.sign-in.social")
      raise Bodiless
    end
  end
end
