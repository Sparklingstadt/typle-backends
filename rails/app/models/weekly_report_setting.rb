# Who gets the weekly report mail (typle_weekly_reports; src/server/weeklyReportSettings.ts and weeklyReportRun.ts,
# server/internal/store/reports.go). The table belongs to typle-r.
class WeeklyReportSetting < ApplicationRecord
  self.table_name = "typle_weekly_reports"

  belongs_to :user, class_name: "AuthUser", foreign_key: :owner_id

  # An account that may be due a report: its address, and the row that says how to write it.
  Due = Struct.new(:owner, :email, :locale, :time_zone, :stop_token, :last_week)

  SAVE = <<~SQL.freeze
    INSERT INTO typle_weekly_reports AS r (owner_id, enabled, locale, time_zone, last_week)
    VALUES (:owner, COALESCE(CAST(:enabled AS boolean), true), :locale, COALESCE(CAST(:time_zone AS text), 'UTC'), :week)
    ON CONFLICT (owner_id) DO UPDATE SET
      enabled = COALESCE(CAST(:enabled AS boolean), r.enabled), locale = EXCLUDED.locale, time_zone = COALESCE(CAST(:time_zone AS text), r.time_zone),
      last_week = CASE WHEN CAST(:enabled AS boolean) AND NOT r.enabled THEN GREATEST(r.last_week, EXCLUDED.last_week) ELSE r.last_week END
    RETURNING r.enabled
  SQL

  class << self
    # Whether owner gets the report: on unless it was turned off.
    def on?(owner) = where(owner_id: owner).pick(:enabled) != false

    # saveReportSetting: saves the language and time zone of owner, and enabled unless it is nil, and answers whether the
    # report is on. week is the latest that is over; a new row, or one turned on again, counts it as done. A nil time_zone
    # keeps the saved one, or takes UTC.
    def store(owner, enabled:, locale:, time_zone:, week:)
      sql = sanitize_sql([SAVE, { owner: owner, enabled: enabled, locale: locale, time_zone: time_zone, week: week.iso8601 }])
      connection.exec_query(sql, "WeeklyReportSetting Save").cast_values.first
    end

    # stopReports: turns off the report whose mail carried token, a UUID; an unknown one changes nothing.
    def stop(token)
      where(stop_token: token).update_all(enabled: false)
      nil
    end

    # The accounts with the report on and a confirmed address whose latest week done with is before latest, the ones waiting
    # longest first.
    def due(latest)
      joins(:user).where(enabled: true, last_week: ...latest.iso8601).where("starts_with(owner_id, ?)", Typle::EmailLogin::PREFIX)
        .where(typle_auth_users: { email_verified: true }).order(:last_week, :created_at)
        .pluck(:owner_id, "typle_auth_users.email", :locale, :time_zone, :stop_token, :last_week)
        .map { |*fields, last_week| Due.new(*fields, Date.iso8601(last_week)) }
    end

    # Moves owner from one week to another; false when another run did already or the report was turned off.
    def move(owner, from, to)
      where(owner_id: owner, enabled: true, last_week: from.iso8601).update_all(last_week: to.iso8601).positive?
    end
  end
end
