# GET /api/auth/callback/github and /api/auth/callback/sid (server/internal/web/auth_callback.go): callbackOAuth of
# better-auth/dist/api/routes/callback.mjs for typle-r's GitHub and Sparklingstadt ID logins. Every answer but a 500 is a
# redirect (302, an empty JSON body), with the cookies the endpoint set kept, as Better Auth keeps those of an APIError.
module Auth
  class CallbacksController < BaseController
    # A failed callback: a redirect to url with ?error=code (and error_description), raised to end the callback.
    class Failed < StandardError
      attr_reader :url, :code, :description

      def initialize(url, code, description = nil)
        super(code)
        @url = url
        @code = code
        @description = description
      end
    end

    # The user info a provider's callback gives handleOAuthUserInfo: the account ID, the user it makes or names (its
    # address made up from it, as the providers of typle-r give it), the account's scope, and the image (nil: none, which
    # leaves the user's as it is).
    CallbackUser = Struct.new(:account_id, :email, :name, :scope, :image, keyword_init: true)

    rescue_from Failed do |failure|
      redirect_failure(failure.url, failure.code, failure.description)
    end

    # In Better Auth's order:
    #
    # - the query schema (a name given twice: ?error=invalid_callback_request at the error page);
    # - no state: state_not_found;
    # - parseState (parseGenericState of better-auth/dist/state.mjs, with storeStateStrategy "database"): the
    #   verification row of the state (none: state_mismatch), its JSON (that does not parse: internal_server_error), its
    #   oauthState and the signed state cookie (another: state_mismatch at the state's errorURL), then the state cookie
    #   removed and the row deleted (only once the cookie checks out, so that a forged request cannot burn the state of
    #   the browser that has it), then its end (passed: state_mismatch);
    # - from here a failure goes to the state's errorURL (or the error page): the provider's error, no code (no_code), a
    #   provider that is not configured (oauth_provider_not_found);
    # - exchangeOAuthCallback: the code for tokens and the user info (github_user, sid_user);
    # - handleOAuthUserInfo (sign_in_user) and a session of 30 days;
    # - setSessionCookie, then sidRelogin's after hook (src/server/sidLogin.ts), which removes the relogin cookie of a
    #   Sparklingstadt ID login that made a session, and the redirect to newUserCallbackURL (a new user) or callbackURL.
    def show
      return unless auth_ready?
      raise_bodiless(RuntimeError.new("no database to read the login's state from")) unless Typle::DatabaseUrl.configured?

      provider = params[:provider]
      query = callback_query
      state = query["state"].to_s
      raise Failed.new(error_page, Typle::OAuthCallback::STATE_NOT_FOUND) if state.empty?

      data = parse_state(state)
      @error_url = or_error_page(data.error_url)
      raise Failed.new(@error_url, query["error"], query["error_description"]) unless query["error"].to_s.empty?

      code = query["code"].to_s
      raise Failed.new(@error_url, Typle::OAuthCallback::NO_CODE) if code.empty?

      user = provider_user(provider, code, query, data)
      raise Failed.new(@error_url, Typle::OAuthCallback::NO_CALLBACK_URL) if data.callback_url.to_s.empty?

      row, register = sign_in_user(provider, user)
      started = guard { AuthSession.create_for(row.id, Time.now + Typle::AuthCookies::SESSION_SECONDS, session_address, session_user_agent) }
      guard { set_session_cookies(started, row) }
      if provider == Typle::Social::SID && Typle::AuthCookies.relogin?(request.headers["Cookie"])
        set_auth_cookie(Typle::AuthCookies.relogin_expire(login_settings.secure))
      end
      response.headers["Location"] = register && !data.new_user_url.to_s.empty? ? data.new_user_url : data.callback_url
      answer_auth(302, "")
    end

    private

    # onAPIError.errorURL of src/server/betterAuth.ts, `${origin}/signin`: where a failed login goes back to without an
    # errorCallbackURL of its own (the callback's defaultErrorURL and parseState's errorURL).
    def error_page = "#{login_settings.origin}/signin"

    # The state's errorURL, or the error page when it has none (parseState: `if (!parsedData.errorURL)`).
    def or_error_page(url) = url.to_s.empty? ? error_page : url

    # redirectOnError: a redirect to url with ?error=code (and error_description when not empty). A url that is no URL
    # makes appendQueryParams throw a TypeError: 500.
    def redirect_failure(url, code, description)
      params = [["error", code]]
      params << ["error_description", description] unless description.to_s.empty?
      response.headers["Location"] = Typle::OAuthCallback.append_query_params(url, params)
      answer_auth(302, "")
    rescue StandardError => e
      Typle::Report.failure(request, e, "auth.callback")
      response.headers.delete("Set-Cookie")
      response.headers.delete("Location")
      head 500
    end

    # The query schema: each name an optional string. A name given twice is refused.
    def callback_query
      Typle::OAuthCallback::PARAMS.each_with_object({}) do |name, query|
        value = Typle::AuthBody.query_value(request.query_string, name)
        raise Failed.new(error_page, Typle::OAuthCallback::INVALID_CALLBACK_REQUEST) if value.is_a?(Array)

        query[name] = value unless value.nil?
      end
    end

    # parseState. Any error of the database is internal_server_error at the error page.
    def parse_state(state)
      identifier = Typle::OAuthState.identifier(state)
      value = recorded { AuthVerification.find_value(identifier) }
      raise Failed.new(error_page, Typle::OAuthCallback::STATE_MISMATCH) if value.nil?

      begin
        data = Typle::OAuthState.parse(value, state)
      rescue Typle::OAuthState::Mismatch => e
        raise Failed.new(or_error_page(e.data.error_url), Typle::OAuthCallback::STATE_MISMATCH)
      rescue Typle::OAuthState::Unreadable
        raise Failed.new(error_page, Typle::OAuthCallback::INTERNAL_SERVER_ERROR)
      end
      state_error_url = or_error_page(data.error_url)
      cookie = Typle::OAuthState.cookie(login_settings.secure)
      raise Failed.new(state_error_url, Typle::OAuthCallback::STATE_MISMATCH) unless signed_cookie(cookie.name) == state

      expire_auth_cookie(cookie)
      recorded { AuthVerification.delete_identifier(identifier) }
      raise Failed.new(state_error_url, Typle::OAuthCallback::STATE_MISMATCH) if data.expires_at < Typle::CookieCache.millis(Time.now)

      data
    end

    # The provider and exchangeOAuthCallback: the user info of the code.
    def provider_user(provider, code, query, data)
      settings = login_settings
      redirect_uri = Typle::Social.callback_url(settings.origin, provider)
      if provider == Typle::Social::GITHUB && settings.github
        github_user(settings.github, code, data, redirect_uri)
      elsif provider == Typle::Social::SID && settings.sid
        sid_user(settings.sid, code, query, data, redirect_uri)
      else
        raise Failed.new(@error_url, Typle::OAuthCallback::PROVIDER_NOT_FOUND)
      end
    end

    # The github provider: Typle::Github.exchange_code and fetch_user.
    def github_user(client, code, data, redirect_uri)
      endpoints = Typle::Social.github_endpoints
      access_token, scope = Typle::Github.exchange_code(endpoints.token, client, code, data.code_verifier, redirect_uri)
      raise Failed.new(@error_url, Typle::OAuthCallback::INVALID_CODE) if access_token.nil?

      profile = begin
        Typle::Github.fetch_user(endpoints.user, access_token)
      rescue Typle::Github::NoUser, Typle::Github::NoAccountId
        raise Failed.new(@error_url, Typle::OAuthCallback::UNABLE_TO_GET_USER_INFO)
      rescue StandardError => e
        raise_bodiless(e)
      end
      id, name, image = Typle::Github.user(profile)
      CallbackUser.new(account_id: profile.account_id, email: Typle::MadeUpLogins.account_email(id), name: name, scope: scope,
                       image: profile.avatar_url && image)
    end

    # genericOAuth's provider for Sparklingstadt ID: the iss of the redirect, the code exchanged (Typle::Sid), and the ID
    # token checked against the ID server's keys (Typle::IdToken), then sidUser.
    def sid_user(config, code, query, data, redirect_uri)
      discovery = begin
        Typle::Oidc.load_discovery(config.issuer)
      rescue StandardError => e
        # genericOAuth skips a provider whose discovery fails: it is not found.
        Typle::Report.failure(request, e, "auth.callback.discovery")
        raise Failed.new(@error_url, Typle::OAuthCallback::PROVIDER_NOT_FOUND)
      end
      # RFC 9207: the iss the ID server sends back must be its issuer. requireIdTokenVerification binds the ID token to
      # the login by the state's nonce.
      raise Failed.new(@error_url, Typle::OAuthCallback::ISSUER_MISMATCH) if !query["iss"].to_s.empty? && query["iss"] != discovery.issuer
      raise Failed.new(@error_url, Typle::OAuthCallback::NONCE_BINDING_MISSING) if data.id_token_nonce.to_s.empty?

      id_token, scope = begin
        Typle::Sid.exchange_code(discovery.token_endpoint, config, code, data.code_verifier, redirect_uri)
      rescue Typle::Sid::CodeRefused
        raise Failed.new(@error_url, Typle::OAuthCallback::INVALID_CODE)
      end
      # getUserInfo: an ID token that does not check out (a key set that cannot be fetched among the reasons), or whose
      # claims sidAccountInfo refuses, gives no user. An OpenID provider's algorithms are the discovery's.
      begin
        raise Typle::IdToken::Invalid, "the token answer has no ID token" if id_token.to_s.empty?

        claims = Typle::IdToken.verify_remote(
          discovery.jwks_uri, id_token,
          issuer: discovery.issuer, audience: config.id, nonce: data.id_token_nonce, now: Time.now, algorithms: discovery.signing_algs,
        )
        id, name = Typle::Sid.user(claims)
      rescue StandardError
        raise Failed.new(@error_url, Typle::OAuthCallback::UNABLE_TO_GET_USER_INFO)
      end
      CallbackUser.new(account_id: claims["sub"], email: Typle::MadeUpLogins.account_email(id), name: name, scope: scope)
    end

    # handleOAuthUserInfo (better-auth/dist/oauth2/link-account.mjs) with accountLinking off and the profile copied onto
    # the user at each sign-in (overrideUserInfoOnSignIn), through typle-r's databaseHooks: the account row's user, or a
    # new user and account (none when a user already has the address: account_not_linked). [user row, whether it was
    # made]. A query of the account or the user that fails is internal_server_error at the error page; a write that
    # fails is an error that is no APIError (500), but for the new user and account, whose failure is
    # unable_to_create_user.
    def sign_in_user(provider, user)
      email = user.email.downcase
      owner = recorded { AuthAccount.owner(provider, user.account_id) }
      if owner
        row = recorded { AuthUser.find_row(owner) }
        # An account row of no user (orphaned): "unable to link account".
        raise Failed.new(@error_url, Typle::OAuthCallback::UNABLE_TO_LINK_ACCOUNT) if row.nil?

        # The account row is updated with the fresh tokens, which typle-r's hook clears; then the provider's name and
        # image are copied onto the user, which typle-r's hook keeps from changing the address or blanking the name.
        row = guard do
          AuthAccount.update_on_sign_in(provider, user.account_id)
          AuthUser.update_profile(row.id, user.name, user.image)
          AuthUser.find_row(row.id) || row
        end
        return [row, false]
      end

      # A user of this address without this account: accountLinking is off, so "account not linked".
      raise Failed.new(@error_url, Typle::OAuthCallback::ACCOUNT_NOT_LINKED) if recorded { AuthUser.email_taken?(email) }

      # typle-r's user-create hook takes the id back from the made-up address, and throws when it makes none.
      id = Typle::MadeUpLogins.account_id_from_email(email)
      raise Failed.new(@error_url, Typle::OAuthCallback::UNABLE_TO_CREATE_USER) if id.nil?

      row = Typle::CookieCache::UserRow.new(id: id, name: user.name, email: Typle::MadeUpLogins.account_email(id), email_verified: true,
                                            image: user.image)
      begin
        [AuthAccount.create_with_user(row, provider, user.account_id, user.scope), true]
      rescue StandardError => e
        Typle::Report.failure(request, e, "auth.callback")
        raise Failed.new(@error_url, Typle::OAuthCallback::UNABLE_TO_CREATE_USER)
      end
    end

    # Runs the block; a failure of the database in it is reported and is internal_server_error at the error page.
    def recorded
      yield
    rescue StandardError => e
      Typle::Report.failure(request, e, "auth.callback")
      raise Failed.new(error_page, Typle::OAuthCallback::INTERNAL_SERVER_ERROR)
    end

    # Runs the block; a failure in it is an error that is no APIError: 500 without a body or cookies.
    def guard
      yield
    rescue StandardError => e
      raise_bodiless(e)
    end

    def raise_bodiless(error)
      Typle::Report.failure(request, error, "auth.callback")
      raise Bodiless
    end
  end
end
