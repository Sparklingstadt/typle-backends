# An account row of Better Auth (typle_auth_accounts, migration 0042 of typle-r): which provider account (provider_id,
# account_id: GitHub's numeric id; the Sparklingstadt ID rows made before typle-r v2.72.0 are left as they are) belongs
# to which user. typle-r keeps none of the provider's tokens on them (NO_TOKENS of databaseHooks.account in
# src/server/betterAuth.ts), so the token columns are always NULL. The table belongs to typle-r. The rows are read and
# written as Better Auth's internal adapter reads and writes them (server/internal/store/auth.go).
class AuthAccount < ApplicationRecord
  self.table_name = "typle_auth_accounts"

  # The provider of the rows that hold the password of the email login; their account_id is the user's id.
  CREDENTIAL = "credential".freeze
  PASSWORD_JOIN = "LEFT JOIN typle_auth_accounts credentials ON credentials.user_id = typle_auth_users.id " \
                  "AND credentials.provider_id = '#{CREDENTIAL}' AND credentials.account_id = typle_auth_users.id".freeze

  # A sign-up whose user row could not be made, such as when another made the same address first.
  class UserNotCreated < StandardError; end

  class << self
    # The password of the user's account row (findCredentialAccount; server/internal/store/email.go); nil when it has none.
    def password_hash(user_id) = where(user_id: user_id, provider_id: CREDENTIAL, account_id: user_id).pick(:password)

    # Makes the user id of email, named by what is before the @, and its password in one transaction, as signUpEmail does.
    # Raises UserNotCreated when the user's own row is the one that fails.
    def create_with_password(id, email, hash)
      transaction do
        begin
          AuthUser.create_row(Typle::CookieCache::UserRow.new(id: id, name: email.split("@").first, email: email, email_verified: false))
        rescue ActiveRecord::ActiveRecordError
          raise UserNotCreated, "the user could not be created"
        end
        insert_password(id, hash)
      end
      nil
    end

    # resetCredentialPassword: in one transaction it spends the verification row, ends the user's sessions and sets the
    # password. False, and nothing changes, when the row is gone.
    def reset_password(identifier, user_id, hash)
      transaction do
        next false if AuthVerification.where(identifier: identifier).delete_all.zero?

        AuthSession.delete_user_sessions(user_id)
        insert_password(user_id, hash) unless update_password(user_id, hash)
        true
      end
    end

    # The write of changePassword with revokeOtherSessions: in one transaction it ends every session of the user, sets the
    # password and starts a new session, which it returns.
    def change_password(user_id, hash, expires_at, ip_address, user_agent)
      transaction do
        AuthSession.delete_user_sessions(user_id)
        update_password(user_id, hash)
        AuthSession.create_for(user_id, expires_at, ip_address, user_agent)
      end
    end

    # The user of the account row of a provider account (findAccountOwnerByKey), or nil when there is no row.
    def owner(provider_id, account_id) = where(provider_id: provider_id, account_id: account_id).pick(:user_id)

    # createAccount of the internal adapter: a row with an id of 32 letters and digits, made now, with the scope the
    # token answer granted (its scopes joined by commas, "" for none) and no token.
    def create_row(user_id, provider_id, account_id, scope)
      created = AuthUser.date_now
      insert_all!([{ id: Typle::AuthId.generate, account_id: account_id, provider_id: provider_id, user_id: user_id, scope: scope,
                     created_at: created, updated_at: created }], record_timestamps: false, returning: false)
      nil
    end

    # The sign-up of handleOAuthUserInfo (better-auth/dist/oauth2/link-account.mjs): the user (as AuthUser.create_row
    # makes it) and its account row (as create_row), in one transaction (runWithTransaction), so that neither is kept
    # without the other. The user as it is stored.
    def create_with_user(user, provider_id, account_id, scope)
      transaction do
        made = AuthUser.create_row(user)
        create_row(made.id, provider_id, account_id, scope)
        made
      end
    end

    # The updateAccount of a sign-in to an account that has its row: the fresh tokens it would write are cleared by
    # typle-r's hook, so only updated_at changes (and a token left by anything else is cleared).
    def update_on_sign_in(provider_id, account_id)
      where(provider_id: provider_id, account_id: account_id).update_all(
        access_token: nil, refresh_token: nil, id_token: nil, access_token_expires_at: nil, refresh_token_expires_at: nil,
        updated_at: AuthUser.date_now,
      )
      nil
    end

    private

    def update_password(user_id, hash)
      where(user_id: user_id, provider_id: CREDENTIAL, account_id: user_id).update_all(password: hash, updated_at: AuthUser.date_now).positive?
    end

    def insert_password(user_id, hash)
      created = AuthUser.date_now
      insert_all!([{ id: Typle::AuthId.generate, account_id: user_id, provider_id: CREDENTIAL, user_id: user_id, password: hash,
                     created_at: created, updated_at: created }], record_timestamps: false, returning: false)
    end
  end
end
