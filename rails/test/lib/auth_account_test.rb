require "test_helper"

# The account rows of the OAuth logins and the user writes of a sign-in, as Better Auth's internal adapter makes them
# with typle-r's hooks (TestAccountRows of server/internal/store/auth_test.go), against the real tables when
# TYPLE_TEST_DATABASE_URL is set.
class AuthAccountTest < ActiveSupport::TestCase
  setup do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    @sub = SecureRandom.hex(8)
    @id = "rails-test:#{@sub}"
  end

  teardown { AuthUser.where(id: [@id, "#{@id}x"]).delete_all if @id }

  def account_row(provider)
    AuthAccount.where(provider_id: provider, account_id: @sub)
      .pick(:id, :scope, Arel.sql("num_nonnulls(access_token, refresh_token, id_token, access_token_expires_at, refresh_token_expires_at, password)"))
  end

  test "account rows" do
    assert_nil AuthAccount.owner("rails-test", @sub)
    assert_not AuthUser.email_taken?("#{@id}@users.invalid")
    image = "https://example.test/a.png"
    user = AuthAccount.create_with_user(
      Typle::CookieCache::UserRow.new(id: @id, name: "Ann", email: "#{@id}@users.invalid", email_verified: true, image: image), "rails-test", @sub, "",
    )
    assert_equal [@id, "Ann"], [user.id, user.name]
    assert_kind_of Time, user.created_at
    assert_equal @id, AuthAccount.owner("rails-test", @sub)
    assert AuthUser.email_taken?("#{@id.upcase}@USERS.INVALID")
    id, scope, tokens = account_row("rails-test")
    assert_match(/\A[A-Za-z0-9]{32}\z/, id)
    # The scope is "" (scopes joined), not NULL; no token is kept.
    assert_equal ["", 0], [scope, tokens]

    # A second account of the same provider account is refused; one of another provider for the same user is not.
    assert_raises(ActiveRecord::RecordNotUnique) { AuthAccount.create_row(@id, "rails-test", @sub, "") }
    AuthAccount.create_row(@id, "rails-test-2", @sub, "openid,email")
    assert_equal "openid,email", account_row("rails-test-2")[1]
    # A user whose account cannot be made is not made either.
    other = "#{@id}x"
    assert_raises(ActiveRecord::RecordNotUnique) do
      AuthAccount.create_with_user(Typle::CookieCache::UserRow.new(id: other, name: "B", email: "#{other}@users.invalid", email_verified: true),
                                   "rails-test", @sub, "")
    end
    assert_nil AuthUser.find_row(other)

    # A sign-in updates the account row, still without tokens.
    AuthAccount.where(provider_id: "rails-test", account_id: @sub).update_all(access_token: "x", updated_at: Time.now - 3600)
    AuthAccount.update_on_sign_in("rails-test", @sub)
    assert_equal 0, account_row("rails-test")[2]
    assert_operator AuthAccount.where(provider_id: "rails-test", account_id: @sub).pick(:updated_at), :>, Time.now - 60

    # The profile follows the provider: a new name and image; a blank name and no image leave them; the address never
    # changes.
    AuthUser.update_profile(@id, "Bob", nil)
    got = AuthUser.find_row(@id)
    assert_equal ["Bob", image, "#{@id}@users.invalid"], [got.name, got.image, got.email]
    assert_operator got.updated_at, :>=, user.updated_at
    AuthUser.update_profile(@id, "  ", "https://example.test/b.png")
    got = AuthUser.find_row(@id)
    assert_equal ["Bob", "https://example.test/b.png"], [got.name, got.image]
  end
end
