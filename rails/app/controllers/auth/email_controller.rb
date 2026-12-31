# The login with an email address and a password (server/internal/web/auth_email.go): Better Auth's endpoints
# (better-auth/dist/api/routes/sign-up.mjs, sign-in.mjs, password.mjs, email-verification.mjs and update-user.mjs) with the
# hooks typle-r puts around them and the endpoint it adds (src/server/emailLogin.ts). Where it is off (no mail),
# Auth::BaseController has answered 404 already. No answer tells whether an address has an account.
#
# For each request the order is: the body and its origin (auth_post), the hook before, the body schema, form_csrf! where the
# endpoint has it, the endpoint, the hook after. A Typle::ApiError keeps the cookies set so far; any other failure is a 500
# without a body or cookies (Auth::BaseController).
module Auth
  class EmailController < BaseController
    STATUS_TRUE = '{"status":true}'.freeze
    RESET_IDENTIFIER = "reset-password:".freeze
    RESET_TOKEN_LENGTH = 24
    RESEND_FLOOR = 0.5

    # Better Auth's errors, each [status, message, code] of BASE_ERROR_CODES, and typle-r's own two.
    ERRORS = {
      invalid_email: [400, "Invalid email", "INVALID_EMAIL"],
      invalid_password: [400, "Invalid password", "INVALID_PASSWORD"],
      invalid_token: [400, "Invalid token", "INVALID_TOKEN"],
      invalid_email_or_password: [401, "Invalid email or password", "INVALID_EMAIL_OR_PASSWORD"],
      email_not_verified: [403, "Email not verified", "EMAIL_NOT_VERIFIED"],
      password_too_long: [400, "Password too long", "PASSWORD_TOO_LONG"],
      user_not_found: [400, "User not found", "USER_NOT_FOUND"],
      failed_to_create_user: [422, "Failed to create user", "FAILED_TO_CREATE_USER"],
      credential_not_found: [400, "Credential account not found", "CREDENTIAL_ACCOUNT_NOT_FOUND"],
      unauthorized: [401, "Unauthorized", "UNAUTHORIZED"],
      weak_password: [400, "The new password does not meet the rule", "WEAK_PASSWORD"],
      too_many_requests: [429, "Too many requests"],
    }.freeze

    before_action :require_start

    # POST sign-up/email. An address that has a confirmed account gets a notice instead of a link, and an account nobody
    # confirmed is replaced; the answer is the same for all.
    def sign_up
      read_post(form: true)
      email = address!
      password = text("password")
      # A password that will be refused must not count, nor replace the account below.
      refuse_with(:invalid_password) if password.nil? || Typle::EmailLogin.password_problem?(password)
      refuse_with(:too_many_requests) unless AuthLimit.count_hit(Typle::EmailLogin.signup_ip(ip), now)
      unless may_mail?(email)
        remember_signup
        return answer_auth(200, STATUS_TRUE)
      end
      # An account whose address was never confirmed may be someone else's attempt: it goes with its password and its link.
      AuthUser.delete_unconfirmed(email)

      check_schema(email, "image" => "string", "callbackURL" => "string", "rememberMe" => "boolean")
      form_csrf!
      taken = AuthUser.email_taken?(email)
      # Made for an address that has an account too, so that both take as long.
      hash = Typle::Password.hash_of(password)
      id = Typle::EmailLogin.new_account_id
      if taken
        send_mail(email, Typle::Mail.registered(locale, "#{login_settings.origin}/signin"))
      else
        begin
          AuthAccount.create_with_password(id, email, hash)
        rescue AuthAccount::UserNotCreated => e
          Typle::Report.failure(request, e, "auth.sign-up.email")
          refuse_with(:failed_to_create_user)
        end
        send_confirmation(email, id)
      end
      # An account that was not made gets an ID that leads to none, so that the answers look alike.
      remember_signup(id)
      answer_auth(200, STATUS_TRUE)
    end

    # POST sign-in/email. An attempt is counted before the password is checked, so that attempts sent together cannot pass
    # the limit, and a right password takes it back.
    def sign_in
      read_post(form: true)
      email = address!
      refuse_with(:invalid_email_or_password) unless may_try?(email)
      password = text("password")
      issues = Typle::AuthValidation.new
      if password.nil?
        issues.add("password", "Invalid input: expected string, received #{Typle::AuthBody.js_type(@fields["password"], defined: @fields.key?("password"))}")
      end
      issues.expect(@fields, "callbackURL", "string")
      issues.expect(@fields, "rememberMe", "boolean")
      issues.check!
      form_csrf!
      refuse_with(:invalid_email) unless Typle::EmailLogin.zod_email?(email)
      refuse_with(:password_too_long) if Typle::EmailLogin.password_too_long?(password)
      user, hash = AuthUser.find_with_password(email)
      if hash.nil?
        Typle::Password.hash_of(password) # As long as a check would take.
        refuse_with(:invalid_email_or_password)
      end
      refuse_with(:invalid_email_or_password) unless Typle::Password.verify(hash, password)
      # The password was right, though the address may still have to be confirmed.
      forgive(email)
      refuse_with(:email_not_verified) unless user.email_verified

      session = start_session(user, remember: @fields["rememberMe"] != false)
      callback = text("callbackURL")
      redirect = callback.present?
      response.headers["Location"] = callback if redirect
      answer_auth(200, %({"redirect":#{redirect},"token":#{js(session.token)},#{%("url":#{js(callback)},) if callback}"user":#{Typle::CookieCache.user_output(user)}}))
    end

    # POST send-verification-email, which asks for the link of a sign-up again. The hook hides the session of the browser from
    # it, so that a visitor signed in to another account can ask too. It never answers in less than half a second, as Better
    # Auth does.
    def send_verification
      read_post
      email = address!
      return answer_auth(200, STATUS_TRUE) unless may_mail?(email)

      check_schema(email, "callbackURL" => "string")
      started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
      user, = AuthUser.find_with_password(email)
      send_confirmation(email, user.id) if user && !user.email_verified
      left = RESEND_FLOOR - (Process.clock_gettime(Process::CLOCK_MONOTONIC) - started)
      sleep(left) if left.positive?
      answer_auth(200, STATUS_TRUE)
    end

    # POST confirm-email, typle-r's own: it confirms an address with the token of a mailed link and signs in. The link only
    # shows who has the mailbox, and someone else may have chosen the password of the account it names, so the browser must
    # be the one that signed the account up, or the password must come with the token; else the answer asks for it
    # ("password").
    def confirm
      read_post
      form_csrf!
      email, user_id = Typle::ConfirmToken.read(text("token").to_s, login_settings.secret, now)
      user = user_id && AuthUser.find_row(user_id)
      refuse_with(:invalid_token) unless user && Typle::EmailLogin.account?(user.id) && user.email == email
      return answer_auth(200, '{"status":"confirmed"}') if user.email_verified

      signup = Typle::EmailLogin.signup_cookie(login_settings.secure)
      if (password = text("password"))
        hash = AuthAccount.password_hash(user.id) if may_try?(user.email)
        refuse_with(:invalid_email_or_password) unless hash && Typle::Password.verify(hash, password)
        forgive(user.email)
      elsif signed_cookie(signup.name) != user.id
        return answer_auth(200, '{"status":"password"}')
      end

      # Another sign-up may have replaced the account since it was read.
      refuse_with(:invalid_token) unless AuthUser.confirm(user.id)
      user.email_verified = true
      start_session(user)
      set_auth_cookie(Typle::AuthCookies.expire(signup))
      answer_auth(200, '{"status":"signedIn"}')
    end

    # POST request-password-reset, which mails the link that sets a new password.
    def request_reset
      read_post
      email = address!
      return answer_auth(200, STATUS_TRUE) unless may_mail?(email)

      check_schema(email, "redirectTo" => "string")
      user, = AuthUser.find_with_password(email)
      if user
        token = Typle::AuthId.generate(RESET_TOKEN_LENGTH)
        AuthVerification.create_row(RESET_IDENTIFIER + token, user.id, now + Typle::EmailLogin::RESET_SECONDS)
        # The token is in the fragment, which reaches neither a server's logs nor the analytics.
        send_mail(user.email, Typle::Mail.reset(locale, "#{login_settings.origin}/reset-password#token=#{token}"))
      else
        AuthVerification.find_value("dummy-verification-token") # A query for an address without an account too.
      end
      answer_auth(200, STATUS_TRUE)
    end

    # POST reset-password: it sets a new password with the token of a mailed link, once, and ends every session of the user.
    # The link reached the address, which confirms it.
    def reset
      read_post
      password = text("newPassword")
      refuse_with(:weak_password) if password.nil? || Typle::EmailLogin.password_problem?(password)
      issues = Typle::AuthValidation.new
      issues.expect(@fields, "token", "string")
      issues.check!
      query = Typle::AuthBody.query_value(request.query_string, "token")
      raise Typle::ApiError.new(400, "[query.token] Invalid input: expected string, received array", "VALIDATION_ERROR") if query.is_a?(Array)

      token = text("token").presence || query.presence or refuse_with(:invalid_token)
      user_id = AuthVerification.find_value(RESET_IDENTIFIER + token, until_time: now) or refuse_with(:invalid_token)
      user = AuthUser.find_row(user_id) or refuse_with(:user_not_found)
      refuse_with(:invalid_token) unless AuthAccount.reset_password(RESET_IDENTIFIER + token, user_id, Typle::Password.hash_of(password))
      AuthUser.confirm(user_id)
      # Its owner may sign in at once after failed attempts.
      AuthLimit.clear_hits(Typle::EmailLogin.login_fail_email(user.email).key)
      answer_auth(200, STATUS_TRUE)
    end

    # POST change-password, for who is signed in with this login. The other sessions always end, whatever the request says,
    # and this browser gets a new one. A wrong password counts as a failed login.
    def change
      read_post
      password, current = text("newPassword"), text("currentPassword")
      refuse_with(:weak_password) if password.nil? || Typle::EmailLogin.password_problem?(password)
      refuse_with(:invalid_password) if current.nil?
      user = session_user or refuse_with(:unauthorized)
      mine = Typle::EmailLogin.account?(user.id)
      refuse_with(:invalid_password) if mine && !may_try?(user.email)
      refuse_with(:password_too_long) if Typle::EmailLogin.password_too_long?(current)
      hash = AuthAccount.password_hash(user.id) if mine
      refuse_with(:credential_not_found) if hash.nil? # No account of another login has a password.
      made = Typle::Password.hash_of(password)
      refuse_with(:invalid_password) unless Typle::Password.verify(hash, current)
      session = AuthAccount.change_password(user.id, made, now + Typle::EmailLogin::SESSION_SECONDS, session_address, session_user_agent)
      set_session_cookies(session, user)
      forgive(user.email)
      # Not the token of the new session, which only its HttpOnly cookie holds.
      answer_auth(200, STATUS_TRUE)
    end

    private

    def require_start
      raise "no database to read the accounts from" if auth_ready? && !Typle::DatabaseUrl.configured?
    end

    def now = @now ||= Time.now

    def ip = @ip ||= Typle::EmailLogin.limit_ip(Typle::Js.header(request.headers["X-Forwarded-For"]))

    def js(text) = Typle::CookieCache.js_string(text)

    def refuse_with(error) = raise(Typle::ApiError.new(*ERRORS.fetch(error)))

    # The body of the request, through originCheckMiddleware. form is whether the endpoint takes a form too.
    def read_post(form: false)
      @takes_form = form
      @fields = auth_post.object || {}
    end

    # The body's member name when it is a string.
    def text(name) = @fields[name].is_a?(String) ? @fields[name] : nil

    # The first thing the hook before looks at: the address of the body, trimmed and lower-cased.
    def address! = Typle::EmailLogin.real_email(text("email").to_s) || refuse_with(:invalid_email)

    # The body schema of an endpoint that takes an address, and optional members of these types.
    def check_schema(email, members)
      issues = Typle::AuthValidation.new
      issues.add("email", "Invalid email address") unless Typle::EmailLogin.zod_email?(email)
      members.each { |name, want| issues.expect(@fields, name, want) }
      issues.check!
    end

    # Counts a hit of the client and one of the address: :client or :address for the limit that refused it, else nil.
    def reserve(client, address)
      return :client unless AuthLimit.count_hit(client, now)
      return if AuthLimit.count_hit(address, now)

      # A blocked address does not use up the client's share.
      AuthLimit.undo_hit(client.key, now)
      :address
    end

    # Counts an attempt at a password; whether it may go on.
    def may_try?(email) = reserve(Typle::EmailLogin.login_fail_ip(ip), Typle::EmailLogin.login_fail_email(email)).nil?

    # Takes an attempt that turned out right back from the limits of failed logins.
    def forgive(email)
      AuthLimit.clear_hits(Typle::EmailLogin.login_fail_email(email).key)
      AuthLimit.undo_hit(Typle::EmailLogin.login_fail_ip(ip).key, now)
    end

    # Counts a mail that email asks for: 429 when the client has had its mails. False when the address has had its own:
    # nothing is to be done then, and the answer must not say so.
    def may_mail?(email)
      refused_by = reserve(Typle::EmailLogin.mail_ip(ip), Typle::EmailLogin.mail_target(email))
      refuse_with(:too_many_requests) if refused_by == :client
      refused_by.nil?
    end

    def locale = Typle::Mail.locale_of(Typle::Js.header(request.headers["Cookie"]))

    # Sends the mail beside the answer (Typle::Mailer.beside), counted in the day's cap of all mail first. What it logs names
    # neither the address nor the link.
    def send_mail(to, mail)
      mailer, asked = login_settings.mailer, request
      Typle::Mailer.beside do
        at = Time.now
        raise "the mails of the day are used up" unless AuthLimit.count_hit(Typle::EmailLogin.mail_daily(mailer.scope, at), at)

        mailer.deliver(to, mail)
        AuthLimit.prune(at)
      rescue StandardError => e
        Typle::Report.failure(asked, e, "auth.mail")
      end
    end

    # sendVerificationEmail: the link to the app's own page, with the page to come back to.
    def send_confirmation(email, user_id)
      return_to = Typle::Sessions.encode_uri_component(Typle::EmailLogin.return_path(text("callbackURL").presence || "/"))
      token = Typle::ConfirmToken.make(login_settings.secret, email, user_id, now)
      send_mail(email, Typle::Mail.verify(locale, "#{login_settings.origin}/verified?returnTo=#{return_to}#token=#{token}"))
    end

    # Names the account this browser signed up in a cookie.
    def remember_signup(user_id = Typle::EmailLogin.new_account_id)
      settings = login_settings
      set_auth_cookie(Typle::AuthCookies.set_cookie(Typle::EmailLogin.signup_cookie(settings.secure), Typle::Sessions.sign(user_id, settings.secret)))
    end

    # Starts a session of user and sets its cookies; remember nil leaves it to the dont_remember cookie.
    def start_session(user, remember: nil)
      seconds = remember == false ? Typle::EmailLogin::UNREMEMBERED_SECONDS : Typle::EmailLogin::SESSION_SECONDS
      AuthSession.create_for(user.id, now + seconds, session_address, session_user_agent)
        .tap { |session| set_session_cookies(session, user, remember: remember) }
    end

    # The user the request is signed in as, read from the session's row (getSessionFromCtx with disableCookieCache). As there
    # it sets the cookies get-session would: a session that is over is removed from the browser, and one that is not has its
    # cache renewed, twice, as the hook and then the endpoint's own middleware read it. A database that fails reads as signed
    # out.
    def session_user
      token_cookie, data_cookie, dont_cookie = login_cookies
      token = signed_cookie(token_cookie.name) or return nil
      session, user = AuthSession.find_with_user(token)
      if session.nil? || session.expires_at < now
        AuthSession.delete_token(token) if session
        [token_cookie, data_cookie, dont_cookie].each { |cookie| expire_auth_cookie(cookie) }
        return nil
      end
      if signed_cookie(dont_cookie.name).nil? && !query_flag?("disableRefresh")
        payload = Typle::CookieCache::Payload.new(session: session, user: user)
        cache = Typle::CookieCache.encode(payload, login_settings.secret, data_cookie.max_age, now)
        2.times { set_cookie_cache(data_cookie, cache) }
      end
      user
    rescue ActiveRecord::ActiveRecordError => e
      Typle::Report.failure(request, e, "auth.change-password")
      nil
    end
  end
end
