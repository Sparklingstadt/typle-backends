module Typle
  # sendWeeklyReports of src/server/weeklyReportRun.ts (server/internal/web/weekly_report.go): mails the latest week that is
  # over where the reader is, to those who have not had it, so the time zones behind Japan, the mails over the day's cap and
  # those Resend refused are left to the next run. The block is told of each failure.
  class WeeklyRun
    # What a run did (RunResult): mails sent, weeks without practice, accounts that failed, and whether some were left for the
    # next run.
    Result = Struct.new(:sent, :empty, :failed, :left)

    # How long a run begins with new accounts (BUDGET_MS), under the route's maxDuration of 300 s.
    BUDGET = 240

    def initialize(origin, mailer, now: Time.now, &report)
      @origin = origin
      @mailer = mailer
      @now = now
      @report = report
      @result = Result.new(0, 0, 0, false)
    end

    def call
      stop_at = clock + BUDGET
      # No time zone is more than a day ahead of UTC, so no week that is over anywhere starts later than this.
      WeeklyReportSetting.due(@now.getutc.to_date - 6).each do |account|
        zone = WeeklyReport.time_zone(account.time_zone) or raise "a saved time zone is not known"
        week = WeeklyReport.last_ended_week(@now, zone)
        next if week <= account.last_week

        @result.left = clock >= stop_at || !mail(account, week, zone)
        break if @result.left
      rescue StandardError => e
        @result.failed += 1
        refused = e.is_a?(Mailer::Refused)
        # Only the kind of error: its message may quote the account's data.
        @report&.call(refused ? e : RuntimeError.new(e.class.name))
        @result.left = refused && e.status == 429
        break if @result.left
      end
      @result
    end

    private

    def clock = Process.clock_gettime(Process::CLOCK_MONOTONIC)

    # Mails account its report of week, and counts what it did. False when the mails of the day are used up.
    def mail(account, week, zone)
      report = report_of(account.owner, week, zone)
      if report.nil?
        @result.empty += 1 if WeeklyReportSetting.move(account.owner, account.last_week, week)
        return true
      end
      links = WeeklyMail::Links.new("#{@origin}/home", "#{@origin}/unsubscribe#token=#{account.stop_token}", "#{@origin}/api/unsubscribe?token=#{account.stop_token}")
      message = WeeklyMail.build(report, account.locale, links)
      daily = EmailLogin.mail_daily(@mailer.scope, @now, reserve: 30)
      return false unless AuthLimit.count_hit(daily, @now)

      # Taken before the mail goes, so that two runs at once cannot both send it.
      unless WeeklyReportSetting.move(account.owner, account.last_week, week)
        AuthLimit.undo_hit(daily.key, @now)
        return true
      end
      begin
        @mailer.deliver(account.email, message)
      rescue Mailer::Refused
        # Not sent for certain: the next day's run tries again. After any other failure it may have arrived, and a week that is
        # missing once is better than one that comes twice.
        WeeklyReportSetting.move(account.owner, week, account.last_week)
        raise
      end
      @result.sent += 1
      true
    end

    # The report of an account's saved data; nil when nothing was practised in the week.
    def report_of(owner, week, zone)
      saved = WorkspaceStore.read(owner) or return nil
      # As the app reads it: a followed pack is saved without its words.
      document = WorkspaceDocuments.decode(saved.lists, saved.packs, saved.devices, saved.interests.nil? ? Value::UNDEFINED : saved.interests)
      WeeklyReport.build(Catalog.followed(document.library).lists, week, zone)
    end
  end
end
