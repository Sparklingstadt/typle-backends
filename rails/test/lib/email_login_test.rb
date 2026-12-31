require "test_helper"
require_relative "../fake_http"

# The email login's own functions against what typle-r's answer (server/internal/auth/email_test.go,
# server/internal/password and server/internal/mail).
class EmailLoginTest < ActiveSupport::TestCase
  FIXTURE = Fixtures.generated("email-login")

  def each_answer(name)
    items = FIXTURE.fetch(name)
    assert_not_empty items
    items.each { |item| assert_equal [item["output"]], [yield(item["input"])], "#{name}(#{item["input"].inspect})" }
  end

  test "addresses, passwords, return paths, client addresses and languages match typle-r" do
    each_answer("realEmail") { |input| Typle::EmailLogin.real_email(input) }
    each_answer("passwordProblem") { |input| Typle::EmailLogin.password_problem?(input) }
    each_answer("returnPath") { |input| Typle::EmailLogin.return_path(input) }
    each_answer("clientIp") { |input| Typle::EmailLogin.limit_ip(input) }
    each_answer("mailLocale") { |input| Typle::Mail.locale_of(input) }
  end

  test "hashes match Better Auth's" do
    FIXTURE["passwords"].each do |item|
      assert Typle::Password.verify(item["hash"], item["password"]), item["password"]
      assert_not Typle::Password.verify(item["hash"], "#{item["password"]}x")
    end
    made = Typle::Password.hash_of("ｐａｓｓ")
    assert_match(/\A\h{32}:\h{128}\z/, made)
    assert Typle::Password.verify(made, "pass")
    assert_raises(Typle::Password::InvalidHash) { Typle::Password.verify("broken", "pass") }
  end

  test "the token of a confirmation link matches Better Auth's" do
    secret, issued, email, id, token = FIXTURE["token"].values_at("secret", "issuedAt", "email", "userId", "token")
    at = Time.at(issued)
    assert_equal token, Typle::ConfirmToken.make(secret, email, id, at)
    assert_equal [email, id], Typle::ConfirmToken.read(token, secret, at + Typle::EmailLogin::CONFIRM_SECONDS - 1)
    assert_nil Typle::ConfirmToken.read(token, secret, at + Typle::EmailLogin::CONFIRM_SECONDS)
    assert_nil Typle::ConfirmToken.read(token, "another", at)
    assert_nil Typle::ConfirmToken.read("broken", secret, at)
  end

  test "account IDs and the day's limit" do
    assert_match(/\Aemail:\h{8}-\h{4}-4\h{3}-[89ab]\h{3}-\h{12}\z/, Typle::EmailLogin.new_account_id)
    now = Time.new(2026, 12, 31, 23, 59, 0, "-01:00")
    assert_equal ["mail:global:2027-01-01", 80, 86_400, 0], Typle::EmailLogin.mail_daily("", now).to_a
    assert_equal ["mail:global:e2e:2027-01-01", 80, 86_400, 30], Typle::EmailLogin.mail_daily("e2e", now, reserve: 30).to_a
  end

  test "the mails match typle-r's" do
    link = FIXTURE["mails"]["link"]
    Typle::Mail::LOCALES.each do |locale|
      %w[verify reset registered].each do |kind|
        assert_equal FIXTURE["mails"][locale][kind], Typle::Mail.public_send(kind, locale, link).to_h.compact.transform_keys(&:to_s), "#{locale} #{kind}"
      end
    end
  end

  test "a mail is sent as Resend takes it, and one it refuses is told from one that may have gone" do
    status = 200
    resend = FakeHttp.new { [status, {}, "{}"] }
    mailer = Typle::Mailer.new(key: "key", from: "Typle <a@example.test>", url: resend.url)
    mailer.deliver("b@example.test", Typle::Mail.new("S", "a & b"))
    sent = resend.requests.last
    assert_equal ['{"from":"Typle <a@example.test>","to":["b@example.test"],"subject":"S","text":"a & b"}', "Bearer key", "application/json"],
                 [sent.body, *sent.headers.values_at("authorization", "content-type")]
    status = 429
    assert_equal 429, assert_raises(Typle::Mailer::Refused) { mailer.deliver("b@example.test", Typle::Mail.new("S", "")) }.status
    resend.close
    assert_raises(SystemCallError) { mailer.deliver("b@example.test", Typle::Mail.new("S", "")) }
  end
end
