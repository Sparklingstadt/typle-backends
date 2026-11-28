module Typle
  # The made-up accounts of the logins that have no provider behind them (server/internal/auth/local.go and demo.go):
  # the local login of src/server/localLogin.ts and the demo login of src/server/demoLogin.ts.
  module MadeUpLogins
    # A user row's id, name and image.
    User = Struct.new(:id, :name, :image)

    # LOCAL_USER: github:0, of no GitHub user.
    LOCAL_USER = User.new("github:0", "ローカル練習用", "").freeze
    # DEMO_USER: the shared demo account.
    DEMO_USER = User.new("demo:shared", "デモアカウント", "").freeze

    # How long a local login lasts: typle-r's session.expiresIn, 30 days.
    LOCAL_SESSION = AuthCookies::SESSION_SECONDS
    # DEMO_SESSION_MS: 2 days instead of the usual 30, long enough to outlive one daily reset, short enough that the
    # shared account's sessions do not pile up.
    DEMO_SESSION = 2 * 24 * 60 * 60

    # ACCOUNT_ID of src/server/authUser.ts: the forms of an account ID.
    ACCOUNT_ID = /\A(?:github:[0-9]+|sid:[a-z0-9]{1,64}|demo:shared)\z/
    EMAIL_SUFFIX = "@users.invalid".freeze

    module_function

    # accountIdFromEmail of src/server/authUser.ts: the account ID an address made by account_email stands for, or nil
    # for any other address. typle-r's user-create hook takes the new user's id from it, and refuses (throws) when there
    # is none (server/internal/auth/users.go).
    def account_id_from_email(email)
      id = email.delete_suffix(EMAIL_SUFFIX)
      id if id != email && ACCOUNT_ID.match?(id)
    end

    # accountEmail of src/server/authUser.ts: the address made up for an account ID, so that Better Auth never sees two
    # users with one address.
    def account_email(id) = "#{id}#{EMAIL_SUFFIX}"
  end
end
