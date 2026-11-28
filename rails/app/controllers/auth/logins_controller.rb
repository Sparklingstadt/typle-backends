# POST /api/auth/sign-in/local and sign-in/demo (server/internal/web/auth_local.go, auth_demo.go and signIn of
# auth_login.go): the logins of src/server/localLogin.ts and demoLogin.ts, which need no provider. Where one is off,
# Auth::BaseController has answered 404 already (Typle::AuthPaths.allowed?).
module Auth
  class LoginsController < BaseController
    # The made-up login for development on this machine: github:0, for 30 days.
    def local
      sign_in(Typle::MadeUpLogins::LOCAL_USER, Typle::MadeUpLogins::LOCAL_SESSION, "auth.sign-in.local")
    end

    # The shared demo account's login, a session of 2 days. The first time the user is made, its sample is written
    # (Typle::DemoReset.created), so the demo account gets it without waiting for the day's reset.
    def demo
      sign_in(Typle::MadeUpLogins::DEMO_USER, Typle::MadeUpLogins::DEMO_SESSION, "auth.sign-in.demo") { Typle::DemoReset.created }
    end

    private

    # The endpoint of both logins: after the body and originCheckMiddleware (auth_post), as Better Auth's router runs them
    # before the endpoint's own middleware, and formCsrfMiddleware (form_csrf!), it finds the user or makes it through
    # createUser (email_verified, its address made up by accountEmail; created is called then), starts a session that
    # lasts lifetime seconds, sets the cookies as setSessionCookie does, and answers { user: { id, name, image } }. The
    # endpoints have no body schema: whatever JSON parses is taken.
    #
    # A failure of the database or of created is recorded under operation and answered as better-call answers an error
    # that is no APIError: 500 without a body or cookies. That includes losing the race to make the user to another
    # first login (createUser's insert breaks the user's unique key), as Better Auth's endpoint does not catch it.
    def sign_in(user, lifetime, operation, &created)
      return unless auth_ready?

      auth_post
      form_csrf!
      begin
        raise "no database to sign in with" unless Typle::DatabaseUrl.configured?

        row = AuthUser.find_row(user.id)
        if row.nil?
          row = AuthUser.create_row(Typle::CookieCache::UserRow.new(
            id: user.id, name: user.name, email: Typle::MadeUpLogins.account_email(user.id), email_verified: true, image: user.image,
          ))
          created&.call
        end
        session = AuthSession.create_for(user.id, Time.now + lifetime, session_address, session_user_agent)
        set_session_cookies(session, row)
      rescue StandardError => e
        Typle::Report.failure(request, e, operation)
        raise Bodiless
      end
      answer_auth(200, %({"user":{"id":#{js(row.id)},"name":#{js(row.name)},"image":#{js(row.image.to_s)}}}))
    end

    def js(text) = Typle::CookieCache.js_string(text)
  end
end
