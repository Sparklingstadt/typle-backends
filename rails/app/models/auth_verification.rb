# A verification row of Better Auth (typle_auth_verifications, migration 0042 of typle-r): it holds a login's OAuth state
# while the browser is at the provider (generateGenericState of better-auth/dist/state.mjs), under the identifier
# Typle::OAuthState.identifier. The table belongs to typle-r. The rows are read and written as Better Auth's internal
# adapter reads and writes them (server/internal/store/auth.go).
class AuthVerification < ApplicationRecord
  self.table_name = "typle_auth_verifications"

  # VERIFICATION_CLEANUP_INTERVAL_MS: how often a read of a verification deletes every row that has ended.
  CLEANUP_INTERVAL = 60
  CLEANUP_LOCK = Mutex.new
  @next_cleanup = 0.0

  class << self
    # createVerificationValue of the internal adapter: a row with an id of 32 letters and digits (generateId), made now.
    def create_row(identifier, value, expires_at)
      created = AuthUser.date_now
      insert_all!([{ id: Typle::AuthId.generate, identifier: identifier, value: value, expires_at: AuthUser.to_millisecond(expires_at),
                     created_at: created, updated_at: created }], record_timestamps: false, returning: false)
      nil
    end

    # findVerificationValue of the internal adapter, as the OAuth callback reads its state's row (parseGenericState): the
    # value of the newest row of identifier, whatever its end (the state's own expiresAt is judged by the caller), or nil
    # when there is none. As findVerificationValue does after its read, at most once a minute it deletes every ended row,
    # and otherwise the ended rows of identifier when the row found has ended. With until_time, as a password reset reads its
    # link's row, one that ended before it is none.
    def find_value(identifier, until_time: nil)
      value, expires_at = where(identifier: identifier).order(created_at: :desc).limit(1).pick(:value, :expires_at)
      now = Time.now
      if cleanup_due?
        where(expires_at: ...now).delete_all
      elsif expires_at && expires_at < now
        where(identifier: identifier, expires_at: ...now).delete_all
      end
      value unless until_time && expires_at && expires_at < until_time
    end

    # deleteVerificationByIdentifier: every row of identifier goes, which the callback does once the state cookie checks
    # out.
    def delete_identifier(identifier)
      where(identifier: identifier).delete_all
      nil
    end

    private

    def cleanup_due?
      now = Process.clock_gettime(Process::CLOCK_MONOTONIC)
      CLEANUP_LOCK.synchronize do
        next false if now < @next_cleanup

        @next_cleanup = now + CLEANUP_INTERVAL
        true
      end
    end
  end
end
