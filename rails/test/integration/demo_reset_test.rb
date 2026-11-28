require "test_helper"
require_relative "../auth_helper"

# GET /api/demo/reset as server/internal/web/demo_reset_test.go checks it (answerDemoReset and resetDemoWorkspace of
# src/server/demoReset.ts), and the sample the demo login writes when it makes the demo user.
class DemoResetTest < ActiveSupport::TestCase
  include AuthHelper

  DEMO = Typle::MadeUpLogins::DEMO_USER

  setup do
    ENV.update("CRON_SECRET" => "cron-secret", "DEMO_LOGIN" => "1")
  end

  def reset(authorization = "Bearer cron-secret")
    api_request("GET", "/api/demo/reset", headers: { "Authorization" => authorization })
  end

  def expect_error(answer, status, key)
    assert_equal [status, "{\"error\":\"#{key}\"}\n"], [answer.status, answer.body]
  end

  def expect_private(answer)
    assert_equal ["private, no-store", "Cookie"], [answer.headers["cache-control"], answer.headers["vary"]]
  end

  # Runs the block with a database said to be there (configured) whose demo workspace is at revision (none when nil)
  # and whose writes fail with a conflict the first conflicts times; the revisions written to are collected in @written,
  # the ended sessions deleted in @deleted. read may be a lambda that answers the read instead.
  def with_workspace(revision: 4, conflicts: 0, read: nil, configured: true, &block)
    @written = []
    @deleted = []
    read ||= revision && Typle::WorkspaceStore::Saved.new([], nil, [], nil, revision)
    write = lambda do |owner, at, change|
      assert_equal DEMO.id, owner
      @written << at
      raise Typle::Conflict if (conflicts -= 1) >= 0

      Typle::WorkspaceStore::Saved.new(change.lists, change.packs, change.devices, change.interests, at + 1)
    end
    Typle::DatabaseUrl.stub(:configured?, configured) do
      AuthSession.stub(:delete_ended, ->(owner, now) { @deleted << [owner, now] }) do
        Typle::WorkspaceStore.stub(:read, read) do
          Typle::WorkspaceStore.stub(:write, write) do
            Typle::Report.stub(:failure, ->(_, _, operation) { @reports << operation }, &block)
          end
        end
      end
    end
  end

  test "the reset's refusals" do
    with_workspace do
      { "none" => nil, "wrong" => "Bearer wrong", "no scheme" => "cron-secret", "a prefix" => "Bearer cron-secre",
        "longer" => "Bearer cron-secret2", "another case" => "bearer cron-secret" }.each_value do |authorization|
        expect_error(reset(authorization), 401, "loginRequired")
      end
      # A blank secret matches nothing, not even a blank Bearer.
      with_env("CRON_SECRET" => nil) do
        [nil, "Bearer ", "Bearer"].each { |authorization| expect_error(reset(authorization), 401, "loginRequired") }
      end
      with_env("CRON_SECRET" => "") { expect_error(reset("Bearer "), 401, "loginRequired") }
      # Without DEMO_LOGIN the right secret finds nothing.
      with_env("DEMO_LOGIN" => nil) { expect_error(reset, 404, "notFound") }
      # Only GET (HEAD too is a 405: Next.js does not answer it with GET).
      %w[POST HEAD PUT DELETE].each do |method|
        answer = api_request(method, "/api/demo/reset", headers: { "Authorization" => "Bearer cron-secret" })
        assert_equal [405, "GET"], [answer.status, answer.headers["allow"]], method
      end
      assert_empty @written
      # Neither AUTH_URL nor BETTER_AUTH_SECRET is asked for.
      with_env("AUTH_URL" => nil, "BETTER_AUTH_SECRET" => nil) { assert_equal 200, reset.status }
    end
  end

  test "the reset writes the sample over the saved revision" do
    with_workspace(revision: 4) do
      answer = travel_to(AUTH_NOW) { reset }
      assert_equal [200, "{\"revision\":5}\n"], [answer.status, answer.body]
      expect_private(answer)
      assert_equal [[DEMO.id, AUTH_NOW]], @deleted
      assert_equal [4], @written
    end
    # Nothing saved yet: the first save.
    with_workspace(revision: nil) do
      answer = reset
      assert_equal [200, "{\"revision\":1}\n", [0]], [answer.status, answer.body, @written]
    end
  end

  test "the reset when the database fails" do
    with_workspace(read: ->(_) { raise ActiveRecord::ConnectionNotEstablished, "down" }) do
      expect_error(reset, 503, "databaseUnavailable")
      assert_equal ["demo.reset"], @reports
    end
    # No database at all.
    @reports = []
    with_workspace(configured: false) do
      expect_error(reset, 503, "databaseUnavailable")
      assert_equal ["demo.reset"], @reports
      assert_empty @deleted
    end
  end

  # A visitor's save that comes between the read and the write is a conflict, tried again up to 3 times.
  test "the reset tries again on a conflict" do
    { 0 => 200, 2 => 200, 3 => 503 }.each do |conflicts, want|
      with_workspace(conflicts: conflicts) do
        assert_equal want, reset.status, "#{conflicts} conflicts"
        assert_equal [4] * [conflicts + 1, 3].min, @written, "#{conflicts} conflicts"
      end
    end
  end

  # The demo user as the demo login makes it, so that a later demo login in the same database finds what it would
  # have made.
  def demo_user!
    AuthUser.insert_all([{ id: DEMO.id, name: DEMO.name, email: Typle::MadeUpLogins.account_email(DEMO.id), email_verified: true,
                           image: DEMO.image }], record_timestamps: false)
  end

  def revision_of(owner) = Typle::WorkspaceStore.read(owner)&.revision || 0

  test "the reset against the database" do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    demo_user!
    live = AuthSession.create_for(DEMO.id, Time.now + 3600, "", "")
    ended = AuthSession.create_for(DEMO.id, Time.now - 3600, "", "")
    before = revision_of(DEMO.id)
    answer = reset
    assert_equal [200, "{\"revision\":#{before + 1}}\n"], [answer.status, answer.body]
    expect_private(answer)
    assert_nil AuthSession.find_with_user(ended.token), "the ended demo session is still there"
    assert_not_nil AuthSession.find_with_user(live.token), "the live demo session was deleted"
    saved = Typle::WorkspaceStore.read(DEMO.id)
    assert_equal before + 1, saved.revision
    assert_equal %w[pack-demo-git pack-demo-words demo-pack-0b27f311-38aa-40aa-9c29-ea17e374e1fe demo-pack-english-basic-words],
                 saved.packs.map { |pack| pack["id"] }
    assert_equal 6, saved.lists.find { |list| list["id"] == "demo-git" }["records"].size
    assert_equal %w[programming/linux language/en], saved.interests
    # Reset again: the revision goes up, never back.
    assert_equal "{\"revision\":#{before + 2}}\n", reset.body
  ensure
    AuthSession.where(token: [live&.token, ended&.token].compact).delete_all if Typle::DatabaseUrl.configured?
  end

  # The demo login writes the sample the first time it makes the demo user (Better Auth awaits created()), and not
  # when the user is there.
  test "the first demo login writes the sample" do
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?

    AuthUser.where(id: DEMO.id).delete_all # Its sessions go with it.
    before = revision_of(DEMO.id)
    answer = auth_request("POST", "sign-in/demo")
    assert_equal 200, answer.status, answer.body
    assert_equal before + 1, revision_of(DEMO.id)
    assert_equal [DEMO.name, Typle::MadeUpLogins.account_email(DEMO.id), true], AuthUser.find_row(DEMO.id).then { |user| [user.name, user.email, user.email_verified] }
    assert_equal 200, auth_request("POST", "sign-in/demo").status
    assert_equal before + 1, revision_of(DEMO.id)
  ensure
    AuthSession.where(user_id: DEMO.id).delete_all if Typle::DatabaseUrl.configured?
  end
end
