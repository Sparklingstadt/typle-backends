require "test_helper"
require_relative "../auth_helper"
require_relative "../fake_http"

# The email login and the weekly report on a real database, with a fake Resend (server/internal/web/email_test.go).
class EmailLoginFlowTest < ActiveSupport::TestCase
  include AuthHelper

  FIRST = "first password 1!"
  SECOND = "second password 2!"
  STATUS_TRUE = '{"status":true}'
  SIGNED_IN = '{"status":"signedIn"}'
  REPORT = "/api/account/weekly-report"
  FRESH = "/api/auth/get-session?disableCookieCache=1"

  setup do
    @tag = "rails#{SecureRandom.hex(8)}"
    @mails = []
    @status = 200
    @resend = FakeHttp.new do |sent|
      @mails << JSON.parse(sent.body) if @status == 200
      [@status, {}, "{}"]
    end
    ENV.update("RESEND_API_KEY" => "key", "TYPLE_MAIL_FROM" => "Typle <a@example.test>", "TYPLE_RESEND_URL" => @resend.url,
               "TYPLE_MAIL_CAP_SCOPE" => @tag, "CRON_SECRET" => "cron")
    @jars = Hash.new { |jars, name| jars[name] = {} }
  end

  teardown do
    @resend.close
    next unless Typle::DatabaseUrl.configured?

    ids = AuthUser.where("strpos(email, ?) > 0", @tag).pluck(:id)
    %w[typle_records typle_workspaces].each do |table|
      ActiveRecord::Base.connection.exec_delete(ActiveRecord::Base.sanitize_sql(["DELETE FROM #{table} WHERE owner_id IN (?)", ids])) if ids.any?
    end
    AuthUser.where(id: ids).delete_all
    AuthLimit.where("strpos(key, ?) > 0", @tag).delete_all
  end

  # Runs the block on the real database, the mails sent before the answers.
  def with_database(now: nil, &block)
    skip "TYPLE_TEST_DATABASE_URL is not set" unless Typle::DatabaseUrl.configured?
    travel_to(now, with_usec: true) if now
    Typle::Mailer.stub(:beside, ->(&work) { work.call }, &block)
  end

  def address(name) = "#{name}.#{@tag}@example.test"

  # A request of the browser name, which keeps the cookies it is given and has an address of its own.
  def send_as(name, method, path, body = nil, **headers)
    jar = @jars[name]
    sent = { "X-Forwarded-For" => "#{name}-#{@tag}", "Origin" => BASE }.merge(headers.transform_keys(&:to_s))
    sent["Content-Type"] = "application/json" if body
    answer = api_request(method, path, cookies: jar.presence, headers: sent, body: body && JSON.generate(body))
    answer.set_cookies.each do |set|
      cookie, value = set.split(";").first.split("=", 2)
      set.include?("Max-Age=0") ? jar.delete(cookie) : jar[cookie] = value
    end
    answer
  end

  def post_as(name, path, **fields) = send_as(name, "POST", "/api/auth#{path}", fields)

  def expect(status, body, answer) = assert_equal([status, body], [answer.status, answer.body.chomp])

  def expect_code(status, code, answer) = assert_equal([status, code], [answer.status, JSON.parse(answer.body)["code"]])

  # The link of the latest mail, of which there are to be count, and what follows #token= in it.
  def link(count)
    assert_equal count, @mails.size
    found = @mails.last["text"][/http\S+/]
    [found, found.split("#token=").last]
  end

  # The address of a new, confirmed account the browser name is signed in to.
  def signed_up(name)
    sent = @mails.size
    expect 200, STATUS_TRUE, post_as(name, "/sign-up/email", email: address(name), password: FIRST)
    expect 200, SIGNED_IN, post_as(name, "/confirm-email", token: link(sent + 1).last)
    address(name)
  end

  test "without mail there is neither the login nor the report" do
    ENV.delete("RESEND_API_KEY")
    %w[/api/auth/sign-in/email /api/auth/confirm-email /api/unsubscribe].each do |path|
      expect 404, '{"error":"notFound"}', send_as("a", "POST", path, {})
    end
    expect 404, '{"error":"notFound"}', send_as("a", "GET", REPORT)
  end

  test "signing up, confirming and signing in" do
    with_database do
      typed = " #{address("a").upcase}"
      expect_code 400, "INVALID_PASSWORD", post_as("a", "/sign-up/email", email: typed, password: "password 1234")
      expect 200, STATUS_TRUE, post_as("a", "/sign-up/email", email: typed, password: FIRST, callbackURL: "/edit", id: "x", name: "Eve")
      url, token = link(1)
      assert url.start_with?("#{BASE}/verified?returnTo=%2Fedit#token="), url
      user, = AuthUser.find_with_password(address("a"))
      assert_equal [true, "a.#{@tag}", false], [Typle::EmailLogin.account?(user.id), user.name, user.email_verified]
      expect_code 403, "EMAIL_NOT_VERIFIED", post_as("a", "/sign-in/email", email: address("a"), password: FIRST)

      # Whoever has the link but neither the browser nor the password gets no further.
      expect 200, '{"status":"password"}', post_as("b", "/confirm-email", token: token)
      expect_code 401, "INVALID_EMAIL_OR_PASSWORD", post_as("b", "/confirm-email", token: token, password: SECOND)
      expect 200, SIGNED_IN, post_as("a", "/confirm-email", token: token)
      expect 200, '{"status":"confirmed"}', post_as("b", "/confirm-email", token: token, password: FIRST)
      assert_equal [TOKEN_COOKIE, DATA_COOKIE], @jars["a"].keys # The signup cookie is gone.

      answer = post_as("b", "/sign-in/email", email: address("a"), password: FIRST, rememberMe: false)
      assert_equal 200, answer.status
      assert_includes answer.body, '"user":{"name":"a.'
      assert_in_delta 24.hours, AuthSession.where(user_id: user.id).minimum(:expires_at) - Time.now, 60
      assert @jars["b"][DONT_COOKIE]
    end
  end

  test "signing up does not tell whether an address is taken" do
    with_database do
      email = signed_up("a")
      shapes = [email, address("free")].map do |to|
        answer = post_as("b", "/sign-up/email", email: to, password: SECOND)
        [answer.status, answer.body, answer.set_cookies.map { |set| set.sub(/=[^;]+/, "=") }]
      end
      assert_equal(*shapes)
      assert_equal Typle::Mail.registered("ja", "").subject, @mails[1]["subject"]
      expect_code 401, "INVALID_EMAIL_OR_PASSWORD", post_as("c", "/sign-in/email", email: email, password: "#{FIRST}x")
    end
  end

  test "a sign-up replaces an account nobody confirmed" do
    with_database do
      expect 200, STATUS_TRUE, post_as("attacker", "/sign-up/email", email: address("a"), password: FIRST)
      old = link(1).last
      expect 200, STATUS_TRUE, post_as("owner", "/sign-up/email", email: address("a"), password: SECOND)
      expect_code 400, "INVALID_TOKEN", post_as("attacker", "/confirm-email", token: old)
      token = link(2).last
      expect 200, '{"status":"password"}', post_as("attacker", "/confirm-email", token: token)
      expect 200, SIGNED_IN, post_as("owner", "/confirm-email", token: token)
    end
  end

  test "failed logins and mails are limited" do
    with_database do
      email = signed_up("a")
      5.times { expect_code 401, "INVALID_EMAIL_OR_PASSWORD", post_as("b", "/sign-in/email", email: email, password: SECOND) }
      expect_code 401, "INVALID_EMAIL_OR_PASSWORD", post_as("b", "/sign-in/email", email: email, password: FIRST)
      travel 16.minutes do
        assert_equal 200, post_as("b", "/sign-in/email", email: email, password: FIRST).status
      end
      assert_not AuthLimit.exists?(key: Typle::EmailLogin.login_fail_email(email).key)

      %w[c d e f].each { |name| expect 200, STATUS_TRUE, post_as(name, "/request-password-reset", email: address("m")) }
      assert_equal 3, AuthLimit.where(key: Typle::EmailLogin.mail_target(address("m")).key).pick(:count)
      5.times { |n| expect 200, STATUS_TRUE, post_as("many", "/sign-up/email", email: address("p#{n}"), password: FIRST) }
      expect 429, '{"message":"Too many requests"}', post_as("many", "/sign-up/email", email: address("p5"), password: FIRST)
    end
  end

  test "setting a new password with a mailed link" do
    with_database do
      email = signed_up("a")
      expect 200, STATUS_TRUE, post_as("b", "/request-password-reset", email: email)
      url, token = link(2)
      assert url.start_with?("#{BASE}/reset-password#token="), url
      expect_code 400, "WEAK_PASSWORD", post_as("b", "/reset-password", token: token, newPassword: "short")
      expect 200, STATUS_TRUE, post_as("b", "/reset-password", token: token, newPassword: SECOND)
      expect_code 400, "INVALID_TOKEN", post_as("b", "/reset-password", token: token, newPassword: FIRST)
      expect 200, "null", send_as("a", "GET", FRESH)
      expect_code 401, "INVALID_EMAIL_OR_PASSWORD", post_as("b", "/sign-in/email", email: email, password: FIRST)

      expect 200, STATUS_TRUE, post_as("b", "/request-password-reset", email: email)
      token = link(3).last
      travel 31.minutes do
        expect_code 400, "INVALID_TOKEN", post_as("b", "/reset-password", token: token, newPassword: FIRST)
      end
    end
  end

  test "changing the password ends the other sessions" do
    with_database do
      email = signed_up("a")
      assert_equal 200, post_as("b", "/sign-in/email", email: email, password: FIRST).status
      expect_code 401, "UNAUTHORIZED", post_as("c", "/change-password", currentPassword: FIRST, newPassword: SECOND)
      expect_code 400, "INVALID_PASSWORD", post_as("a", "/change-password", currentPassword: SECOND, newPassword: SECOND)
      expect 200, STATUS_TRUE, post_as("a", "/change-password", currentPassword: FIRST, newPassword: SECOND, revokeOtherSessions: false)
      assert_includes send_as("a", "GET", FRESH).body, email
      expect 200, "null", send_as("b", "GET", FRESH)
    end
  end

  test "an account of another login has no password" do
    with_database do
      id = "github:#{rand(1_000_000_000...2_000_000_000)}"
      AuthUser.create_row(Typle::CookieCache::UserRow.new(id: id, name: "G", email: "#{id}.#{@tag}@users.invalid", email_verified: true))
      session = AuthSession.create_for(id, 1.day.from_now, "", "")
      @jars["g"] = signed_token(session.token)
      expect_code 400, "CREDENTIAL_ACCOUNT_NOT_FOUND", post_as("g", "/change-password", currentPassword: FIRST, newPassword: SECOND)
      expect 403, '{"error":"forbiddenRequest"}', send_as("g", "GET", REPORT)
    end
  end

  test "the weekly report's setting, run and stop link" do
    with_database(now: Time.utc(2026, 12, 23, 3)) do
      email = signed_up("a")
      run = ->(want) { expect 200, want, send_as("cron", "GET", "/api/weekly-report/send", Authorization: "Bearer cron") }
      # The rows of other tests and runs are not this one's.
      WeeklyReportSetting.delete_all
      expect 200, '{"enabled":true}', send_as("a", "GET", REPORT)
      expect 400, '{"error":"invalidWorkspace"}', send_as("a", "PUT", REPORT, { timeZone: "Mars/Base" })
      expect 200, '{"enabled":true}', send_as("a", "PUT", REPORT, { timeZone: "Asia/Tokyo" })
      expect 401, '{"error":"loginRequired"}', send_as("cron", "GET", "/api/weekly-report/send")
      run.('{"sent":0,"empty":0,"failed":0,"left":false}')

      id = AuthUser.where(email: email).pick(:id)
      stop = WeeklyReportSetting.where(owner_id: id).pick(:stop_token)
      list = { id: "one", name: "One", createdAt: "2026-01-01", words: [{ display: "a", input: "a", annotation: "" }], records: [] }
      assert_equal 200, send_as("a", "PUT", "/api/workspace", { accountId: id, revision: 0, lists: [list] }).status
      record = { id: "r1", time: 61, date: "2026-12-22T03:00:00.000Z", mistakes: 0, accuracy: 90 }
      assert_equal 201, send_as("a", "POST", "/api/workspace/records", { accountId: id, listId: "one", record: record }).status

      # The next Monday in Japan, first with Resend refusing the mail: the week stays due.
      travel_to Time.utc(2026, 12, 27, 22)
      @status = 429
      run.('{"sent":0,"empty":0,"failed":1,"left":true}')
      @status = 200
      run.('{"sent":1,"empty":0,"failed":0,"left":false}')
      run.('{"sent":0,"empty":0,"failed":0,"left":false}')
      assert_includes @mails.last["text"], "One: 1回"
      assert_equal "<#{BASE}/api/unsubscribe?token=#{stop}>", @mails.last["headers"]["List-Unsubscribe"]
      travel_to Time.utc(2027, 1, 3, 22)
      run.('{"sent":0,"empty":1,"failed":0,"left":false}')

      # The mail's own link stops it, with neither a session nor the app's Origin; a look at it does not.
      looked = send_as("s", "GET", "/api/unsubscribe?token=#{stop}")
      assert_equal [303, "/unsubscribe#token=#{stop}", nil], [looked.status, looked.headers["location"], looked.headers["content-type"]]
      expect 200, '{"enabled":true}', send_as("a", "GET", REPORT)
      assert_equal 200, send_as("s", "POST", "/api/unsubscribe?token=#{stop}", Origin: nil).status
      expect 200, '{"enabled":false}', send_as("a", "PUT", REPORT, { timeZone: "UTC" })
      assert_equal 400, send_as("s", "POST", "/api/unsubscribe?token=broken").status
    end
  end
end
