# POST /api/auth/sign-in/social (server/internal/web/auth_social.go): signInSocial of better-auth/dist/api/routes/
# sign-in.mjs for typle-r's providers, GitHub (github, when AUTH_GITHUB_ID and AUTH_GITHUB_SECRET are set) and
# Sparklingstadt ID (sid, through genericOAuth, when AUTH_SID_* are set).
module Auth
  class SocialController < BaseController
    PROVIDER_NOT_FOUND = ["Provider not found", "PROVIDER_NOT_FOUND"].freeze

    # In Better Auth's order:
    #
    # - the body is read and originCheckMiddleware checks the origin and the redirects (auth_post);
    # - the before hooks: authPaths (src/server/authPaths.ts) refuses a body with an idToken (400), and sidRelogin asks a
    #   Sparklingstadt ID login with the relogin cookie for the password (prompt=login);
    # - the body schema (400 VALIDATION_ERROR);
    # - a provider that is not configured, or a Sparklingstadt ID whose discovery document cannot be read, is 404
    #   PROVIDER_NOT_FOUND;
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

      relogin = fields["provider"] == Typle::Social::SID && Typle::AuthCookies.relogin?(request.headers["Cookie"])
      input = Typle::SocialBody.validate(body, relogin)
      settings = login_settings
      request_params = {
        scopes: input.scopes, redirect_uri: Typle::Social.callback_url(settings.origin, input.provider), login_hint: input.login_hint,
        additional_params: input.additional_params,
      }
      nonce = false
      if input.provider == Typle::Social::GITHUB && settings.github
        # disableDefaultScope: only the scopes the body asks for.
        request_params.update(endpoint: Typle::Social.github_endpoints.authorize, client_id: settings.github.id)
      elsif input.provider == Typle::Social::SID && settings.sid
        discovery = sid_discovery
        request_params.update(endpoint: discovery.authorization_endpoint, client_id: settings.sid.id)
        # The body's scopes, then the provider's; an OpenID provider is always asked for openid.
        scopes = input.scopes + Typle::Social::SID_SCOPES
        scopes = ["openid", *scopes] if discovery.signing_algs.any? && !scopes.include?("openid")
        request_params[:scopes] = scopes
        # requireIdTokenVerification: the ID token is bound to this login by a nonce.
        nonce = true
      else
        raise Typle::ApiError.new(404, *PROVIDER_NOT_FOUND)
      end

      now = Time.now
      state, data = Typle::OAuthState.generate(
        # c.body?.callbackURL || c.context.options.baseURL
        callback_url: input.callback_url.to_s.empty? ? settings.origin : input.callback_url, error_url: input.error_callback_url,
        new_user_url: input.new_user_callback_url, request_sign_up: input.request_sign_up, additional_data: input.additional_data,
        nonce: nonce, now: now,
      )
      set_auth_cookie(Typle::AuthCookies.set_cookie(Typle::OAuthState.cookie(settings.secure), Typle::Sessions.sign(state, settings.secret)))
      # generateState returns generateGenericState's promise without awaiting it, so its try/catch never turns the
      # database's error into the APIError "Unable to create verification": the error is no APIError, and better-call's
      # router answers 500 without a body, dropping the headers (the state cookie with them).
      bodiless { AuthVerification.create_row(Typle::OAuthState.identifier(state), data.to_json, now + Typle::OAuthState::LIFETIME) }

      # new URL() of a bad endpoint throws a TypeError, which is no APIError: 500 without a body.
      location = bodiless do
        Typle::Social.authorization_url(**request_params, state: state, code_verifier: data.code_verifier, nonce: data.id_token_nonce)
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

    # The Sparklingstadt ID's discovery document: genericOAuth skips a provider whose discovery fails, so it is not found.
    def sid_discovery
      Typle::Oidc.load_discovery(login_settings.sid.issuer)
    rescue StandardError => e
      Typle::Report.failure(request, e, "auth.sign-in.social.discovery")
      raise Typle::ApiError.new(404, *PROVIDER_NOT_FOUND)
    end
  end
end
