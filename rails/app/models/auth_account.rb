# An account row of Better Auth (typle_auth_accounts, migration 0042 of typle-r): which provider account (provider_id,
# account_id: GitHub's numeric id; the Sparklingstadt ID rows made before typle-r v2.72.0 are left as they are) belongs
# to which user. typle-r keeps none of the provider's tokens on them (NO_TOKENS of databaseHooks.account in
# src/server/betterAuth.ts), so the token columns are always NULL. The table belongs to typle-r. The rows are read and
# written as Better Auth's internal adapter reads and writes them (server/internal/store/auth.go).
class AuthAccount < ApplicationRecord
  self.table_name = "typle_auth_accounts"

  class << self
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
  end
end
