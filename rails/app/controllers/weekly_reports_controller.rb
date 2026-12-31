# The weekly report mail (server/internal/web/weekly_report.go): who gets it (src/server/weeklyReportSettings.ts) and the
# daily run that sends it (src/server/weeklyReportRun.ts, Typle::WeeklyRun). Where the app sends no mail there is none (404).
# Other methods are 405 (config/routes.rb).
class WeeklyReportsController < ApplicationController
  STOP_TOKEN = /\A\h{8}(?:-\h{4}){3}-\h{12}\z/

  # The body of a PUT. time_zone is nil, and zone UTC, for one that is not known.
  Change = Struct.new(:enabled, :time_zone, :zone)

  before_action :require_mail, except: :deliver
  before_action :require_login_settings, :require_email_account, only: %i[show update]

  # GET /api/account/weekly-report: whether the signed-in account gets the report.
  def show
    answer_setting { WeeklyReportSetting.on?(@owner) }
  end

  # PUT /api/account/weekly-report saves the time zone and the language of the screen, and enabled when it is given.
  def update
    change = read_change or return refuse(400, "invalidWorkspace")
    answer_setting do
      WeeklyReportSetting.store(@owner, enabled: change.enabled, locale: Typle::Mail.locale_of(Typle::Js.header(request.headers["Cookie"])),
                                        time_zone: change.time_zone, week: Typle::WeeklyReport.last_ended_week(Time.now, change.zone))
    end
  end

  # /api/unsubscribe?token=… (answerUnsubscribe), the List-Unsubscribe URL of the mail. A mail program POSTs to it by itself
  # (RFC 8058), so it asks for neither the app's Origin nor a session: the token is the permission, and all it can do is stop
  # these mails. GET changes nothing and leads to the page with the button.
  def unsubscribe
    unless request.get? || request.post?
      response.headers["Allow"] = "GET, POST"
      return refuse(405, "methodNotAllowed")
    end
    token = Array(Typle::AuthBody.query_value(request.query_string, "token")).first.to_s
    return refuse(400, "forbiddenRequest") unless STOP_TOKEN.match?(token)

    if request.post?
      begin
        WeeklyReportSetting.stop(token)
      rescue StandardError => e
        Typle::Report.failure(request, e, "weeklyReport.unsubscribe")
        return refuse(503, "databaseUnavailable")
      end
    end
    response.headers["Cache-Control"] = "private, no-store"
    response.headers["Location"] = "/unsubscribe#token=#{token}" if request.get?
    request.set_header(Typle::BackendGate::WITHOUT_TYPE, true)
    self.status = request.get? ? 303 : 200
    self.response_body = ""
  end

  # GET /api/weekly-report/send (answerWeeklyReports), which Vercel Cron calls every day with
  # `Authorization: Bearer <CRON_SECRET>`: 401 without that secret, 404 where the app sends no mail, else the run.
  def deliver
    settings = login_settings
    return refuse(401, "loginRequired") unless settings.cron?(Typle::Js.header(request.headers["Authorization"]))
    return refuse(404, "notFound") if settings.mailer.nil?

    raise "AUTH_URL or DATABASE_URL is not set" unless settings.ready? && Typle::DatabaseUrl.configured?

    run = Typle::WeeklyRun.new(settings.origin, settings.mailer) { |error| Typle::Report.failure(request, error, "weeklyReport.mail") }.call
    reply(200, run.to_h.transform_keys(&:to_s))
  rescue StandardError => e
    Typle::Report.failure(request, e, "weeklyReport.send")
    refuse(503, "databaseUnavailable")
  end

  private

  def require_mail
    refuse(404, "notFound") if login_settings.mailer.nil?
  end

  # A write comes from the app's own pages, and only the accounts of the email login have an address.
  def require_email_account
    require_write_request if request.put?
    require_owner unless performed?
    refuse(403, "forbiddenRequest") unless performed? || Typle::EmailLogin.account?(@owner)
  end

  def answer_setting
    reply(200, { "enabled" => yield })
  rescue StandardError => e
    Typle::Report.failure(request, e, "weeklyReport.setting")
    refuse(503, "databaseUnavailable")
  end

  # readChange: exactly timeZone, and enabled when it is to change; nil for anything else. A time zone that is not known is
  # taken only with enabled: turning the report off must work in every browser.
  def read_change
    body = request.body.read(MAX_BODY_BYTES + 1).to_s
    return nil if body.empty? || body.bytesize > MAX_BODY_BYTES

    fields = Typle::JsonValue.parse(decode_body(body))
    return nil unless fields.is_a?(Hash) && (fields.keys - %w[timeZone enabled]).empty? && fields["timeZone"].is_a?(String)
    return nil if fields.key?("enabled") && ![true, false].include?(fields["enabled"])

    zone = Typle::WeeklyReport.time_zone(fields["timeZone"])
    return Change.new(fields["enabled"], fields["timeZone"], zone) if zone

    Change.new(fields["enabled"], nil, Typle::WeeklyReport.time_zone("UTC")) if fields.key?("enabled")
  rescue JSON::ParserError
    nil
  end
end
