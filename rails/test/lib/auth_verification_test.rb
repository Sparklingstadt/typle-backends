require "test_helper"

# The verification rows that hold a login's OAuth state, as Better Auth's internal adapter makes and reads them
# (TestVerificationRows of server/internal/store/auth_test.go), against the real table when TYPLE_TEST_DATABASE_URL is
# set.
class AuthVerificationTest < ActiveSupport::TestCase
  setup do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    @identifier = "auth-state:#{Typle::AuthId.generate}"
  end

  teardown { AuthVerification.delete_identifier(@identifier) if @identifier }

  test "verification rows" do
    later = Time.now + 60
    AuthVerification.create_row(@identifier, '{"old":true}', later)
    sleep 0.005
    AuthVerification.create_row(@identifier, '{"new":true}', later)
    id, expires_at = AuthVerification.where(identifier: @identifier).order(created_at: :desc).pick(:id, :expires_at)
    assert_match(/\A[A-Za-z0-9]{32}\z/, id)
    assert_equal AuthUser.to_millisecond(later), expires_at

    # Reading leaves the rows: a callback whose state cookie does not check out must not burn the state.
    2.times { assert_equal '{"new":true}', AuthVerification.find_value(@identifier) }
    AuthVerification.delete_identifier(@identifier)
    assert_nil AuthVerification.find_value(@identifier)
    AuthVerification.delete_identifier(@identifier) # Deleting again is no failure.

    # An ended row is still read (the state's own expiresAt is judged by the caller), and then deleted.
    AuthVerification.create_row(@identifier, '{"ended":true}', Time.now - 60)
    assert_equal '{"ended":true}', AuthVerification.find_value(@identifier)
    assert_nil AuthVerification.find_value(@identifier), "the ended row was kept"
  end
end
