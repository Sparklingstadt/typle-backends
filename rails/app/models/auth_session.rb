# A session of Better Auth (typle_auth_sessions, migration 0042 of typle-r): the login cookie names one by its token, and
# signing out of every device deletes the user's rows. The table belongs to typle-r. The rows are read and written as
# Better Auth's internal adapter (better-auth/dist/db/internal-adapter.mjs) reads and writes them
# (server/internal/store/auth.go), as Typle::CookieCache::SessionRow and UserRow.
class AuthSession < ApplicationRecord
  self.table_name = "typle_auth_sessions"

  belongs_to :user, class_name: "AuthUser"

  COLUMNS = %w[id token user_id expires_at created_at updated_at ip_address user_agent].freeze

  # The user of the session whose token is token, as Better Auth's findSession and getSession read it: the session's row
  # and its user's, in one statement, and only while the session has not expired at now (expires_at not before now).
  # nil for a token of no session and for an expired one.
  def self.user_of(token, now)
    sub, name, image = joins(:user).where(token: token, expires_at: now..)
      .pick("typle_auth_users.id", "typle_auth_users.name", "typle_auth_users.image")
    sub && Typle::Session.new(sub, name, image.to_s)
  end

  # findSession of the internal adapter: the session row of token and its user's, [session, user], whatever the
  # session's end (getSession judges that). nil for a token of no session.
  def self.find_with_user(token)
    values = joins(:user).where(token: token)
      .pick(*COLUMNS.map { |column| "typle_auth_sessions.#{column}" }, *AuthUser::COLUMNS.map { |column| "typle_auth_users.#{column}" })
    return nil if values.nil?

    [row(values.first(COLUMNS.size)), AuthUser.row(values.drop(COLUMNS.size))]
  end

  # deleteSession: the row of token goes, and nothing happens when there is none.
  def self.delete_token(token)
    where(token: token).delete_all
    nil
  end

  # deleteSessions of a user: signing out of every device.
  def self.delete_user_sessions(user_id)
    where(user_id: user_id).delete_all
    nil
  end

  # The sessions of user_id that ended before now (resetDemoWorkspace in src/server/demoReset.ts: Better Auth deletes an
  # ended session only when it is read again).
  def self.delete_ended(user_id, now)
    where(user_id: user_id).where(expires_at: ...now).delete_all
    nil
  end

  # createSession of the internal adapter: a row for user_id ending at expires_at, with an id and a token of 32 letters
  # and digits each (generateId), made now, and the caller's address and user agent as they are (Better Auth writes ""
  # for those it does not know). The row as it is stored.
  def self.create_for(user_id, expires_at, ip_address, user_agent)
    created = AuthUser.date_now
    session = Typle::CookieCache::SessionRow.new(
      id: Typle::AuthId.generate, token: Typle::AuthId.generate, user_id: user_id, expires_at: AuthUser.to_millisecond(expires_at),
      created_at: created, updated_at: created, ip_address: ip_address, user_agent: user_agent,
    )
    insert_all([session.to_h.slice(*COLUMNS.map(&:to_sym))], record_timestamps: false, returning: false)
    session
  end

  # A row of the values of COLUMNS, in their order.
  def self.row(values)
    fields = COLUMNS.zip(values).to_h
    %w[expires_at created_at updated_at].each { |column| fields[column] = AuthUser.time(fields[column]) }
    Typle::CookieCache::SessionRow.new(**fields.transform_keys(&:to_sym))
  end
end
