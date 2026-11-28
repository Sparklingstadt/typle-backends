require "test_helper"

# The users and sessions of Better Auth as its internal adapter makes and reads them (TestUserAndSessionRows and
# TestGenerateID of server/internal/store/auth_test.go), against the real tables when TYPLE_TEST_DATABASE_URL is set.
class AuthRowsTest < ActiveSupport::TestCase
  ALPHANUMERIC_32 = /\A[A-Za-z0-9]{32}\z/

  test "generateId is 32 letters and digits, never the same" do
    ids = Array.new(50) { Typle::AuthId.generate }
    ids.each { |id| assert_match ALPHANUMERIC_32, id }
    assert_equal 50, ids.uniq.size
    assert_match(/\A[A-Za-z0-9]{8}\z/, Typle::AuthId.generate(8))
    assert_match ALPHANUMERIC_32, Typle::AuthId.generate(0)
  end

  # A user and its sessions are made and read as Better Auth's internal adapter does: ids and tokens of 32 letters and
  # digits, a session found by its token whatever its end (the caller judges that), and signing out of every device
  # deleting every row of a user.
  test "users and sessions" do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    id = "rails-test:#{SecureRandom.hex(8)}"
    image = "https://example.test/a.png"
    user = AuthUser.create_row(Typle::CookieCache::UserRow.new(id: id, name: "Alice", email: "#{id}@users.invalid", email_verified: true, image: image))
    assert_equal [id, "Alice", true, image], [user.id, user.name, user.email_verified, user.image]
    assert_kind_of Time, user.created_at
    assert_equal user.created_at, user.updated_at
    assert_equal 0, user.created_at.nsec % 1_000_000, "a date is to the millisecond, as new Date() has it"

    found = AuthUser.find_row(id)
    assert_equal [user.id, "Alice", "#{id}@users.invalid", true, image, user.created_at, user.updated_at],
                 [found.id, found.name, found.email, found.email_verified, found.image, found.created_at, found.updated_at]
    assert_nil AuthUser.find_row("#{id}x")

    expires = Time.at(Time.now.to_i + 3600, 123, :millisecond)
    row = AuthSession.create_for(id, expires, "203.0.113.5", "Mozilla/5.0")
    assert_match ALPHANUMERIC_32, row.id
    assert_match ALPHANUMERIC_32, row.token
    assert_not_equal row.id, row.token
    assert_equal [id, expires, "203.0.113.5", "Mozilla/5.0"], [row.user_id, row.expires_at, row.ip_address, row.user_agent]
    assert_equal row.created_at, row.updated_at

    got, got_user = AuthSession.find_with_user(row.token)
    assert_equal [row.id, row.token, id, expires, row.created_at, row.updated_at, "203.0.113.5", "Mozilla/5.0"],
                 [got.id, got.token, got.user_id, got.expires_at, got.created_at, got.updated_at, got.ip_address, got.user_agent]
    assert_equal [id, "Alice", user.created_at], [got_user.id, got_user.name, got_user.created_at]
    assert_nil AuthSession.find_with_user("#{row.token}x")
    # The rows read are what the cookie cache writes, as Better Auth writes them.
    assert_match(/\A[A-Za-z0-9_-]+\z/, Typle::CookieCache.encode(Typle::CookieCache::Payload.new(session: got, user: got_user), "s", 300, Time.now))

    # An expired row is still found: getSession reads it, answers null and deletes it.
    past = AuthSession.create_for(id, Time.now - 3600, "", "")
    assert_not_nil AuthSession.find_with_user(past.token)
    AuthSession.delete_token(past.token)
    assert_nil AuthSession.find_with_user(past.token)
    AuthSession.delete_token(past.token) # Deleting a session twice is no failure.

    # Ended sessions of a user go, and only those: the live one and other users' stay.
    live = AuthSession.create_for(id, Time.now + 3600, "", "")
    ended = AuthSession.create_for(id, Time.now - 3600, "", "")
    AuthSession.delete_ended(id, Time.now)
    assert_nil AuthSession.find_with_user(ended.token)
    assert_not_nil AuthSession.find_with_user(live.token)

    AuthSession.delete_user_sessions(id)
    assert_nil AuthSession.find_with_user(row.token)
    assert_nil AuthSession.find_with_user(live.token)
  ensure
    AuthUser.where(id: id).delete_all if id
  end
end
