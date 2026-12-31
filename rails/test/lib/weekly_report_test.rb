require "test_helper"

# The weekly report's figures and mail against what typle-r answers (server/internal/workspace/weekly_test.go and
# server/internal/mail/mail_test.go).
class WeeklyReportTest < ActiveSupport::TestCase
  FIXTURE = Fixtures.generated("weekly-report")

  def totals(fields) = fields && Typle::WeeklyReport::Totals.new(*fields.values_at("count", "seconds", "days", "accuracy"))

  # A report of the fixtures as Typle::WeeklyReport has it.
  def report(fields)
    fields && Typle::WeeklyReport.new(
      week: Date.iso8601(fields["week"]), totals: totals(fields), previous: totals(fields["previous"]), day_seconds: fields["daySeconds"],
      lists: fields["lists"].map(&:values), words: fields["words"].map(&:values),
    )
  end

  test "time zones and the week that ended last match typle-r" do
    fixture = Fixtures.generated("email-login")
    fixture["timeZones"].each { |item| assert_equal item["output"], !Typle::WeeklyReport.time_zone(item["input"]).nil?, item["input"] }
    fixture["lastEndedWeek"].each do |item|
      week = Typle::WeeklyReport.last_ended_week(Time.iso8601(item["now"]), Typle::WeeklyReport.time_zone(item["timeZone"]))
      assert_equal item["week"], week.iso8601, item.inspect
    end
  end

  test "the figures match typle-r's" do
    lists = Typle::WorkspaceDocuments.decode(FIXTURE["lists"], nil, [], Typle::Value::UNDEFINED).library.lists
    FIXTURE["reports"].each do |item|
      made = Typle::WeeklyReport.build(lists, Date.iso8601(item["week"]), Typle::WeeklyReport.time_zone(item["timeZone"]))
      want = report(item["report"])
      want.nil? ? assert_nil(made) : assert_equal(want, made, "#{item["week"]} in #{item["timeZone"]}")
    end
  end

  test "the mails match typle-r's byte for byte" do
    links = Typle::WeeklyMail::Links.new(*FIXTURE["links"].values_at("home", "stop", "oneClick"))
    FIXTURE["mails"].each do |item|
      Typle::Mail::LOCALES.each do |locale|
        want = item["mails"][locale]
        made = Typle::WeeklyMail.build(report(item["report"]), locale, links).to_h.transform_keys(&:to_s)
        assert_equal want, made.slice(*want.keys), "#{item["report"]["week"]} #{locale}"
      end
    end
  end
end
