# The counters that limit the email login (typle_auth_limits; src/server/limits.ts, server/internal/store/email.go), which
# every server shares. The table belongs to typle-r. Every method takes now, never the database's.
class AuthLimit < ApplicationRecord
  self.table_name = "typle_auth_limits"

  COUNT = <<~SQL.freeze
    INSERT INTO typle_auth_limits AS l (key, count, window_start, blocked_until)
    VALUES (:key, 1, CAST(:now AS timestamptz), CASE WHEN 1 >= :max THEN CAST(:now AS timestamptz) + make_interval(secs => :window) END)
    ON CONFLICT (key) DO UPDATE SET
      count = CASE WHEN l.window_start + make_interval(secs => :window) <= CAST(:now AS timestamptz) THEN 1 ELSE l.count + 1 END,
      window_start = CASE WHEN l.window_start + make_interval(secs => :window) <= CAST(:now AS timestamptz) THEN CAST(:now AS timestamptz) ELSE l.window_start END,
      blocked_until = CASE
        WHEN (CASE WHEN l.window_start + make_interval(secs => :window) <= CAST(:now AS timestamptz) THEN 1 ELSE l.count + 1 END) >= :max
        THEN CAST(:now AS timestamptz) + make_interval(secs => :window) END
    WHERE (l.blocked_until IS NULL OR l.blocked_until <= CAST(:now AS timestamptz))
      AND (l.count < :open OR l.window_start + make_interval(secs => :window) <= CAST(:now AS timestamptz))
  SQL

  class << self
    # countHit: counts one hit of limit (Typle::EmailLogin::Limit) in a single upsert, and says whether the hit was
    # recorded. A key that is blocked, or has only the limit's reserve left, is left as it is.
    def count_hit(limit, now)
      sql = sanitize_sql([COUNT, { key: limit.key, now: now.getutc, max: limit.max, window: limit.window, open: limit.max - limit.reserve }])
      connection.exec_update(sql, "AuthLimit Count").positive?
    end

    # undoHit: takes back one hit of an attempt that turned out not to count. It never lifts a block.
    def undo_hit(key, now)
      where(key: key).where("blocked_until IS NULL OR blocked_until <= ?", now).update_all("count = GREATEST(count - 1, 0)")
      nil
    end

    # clearHits: forgets the hits of key.
    def clear_hits(key)
      where(key: key).delete_all
      nil
    end

    # pruneLimits: deletes the rows whose window and block both ended over a day before now.
    def prune(now)
      where(window_start: ...(now - 2.days)).where("blocked_until IS NULL OR blocked_until < ?", now - 1.day).delete_all
      nil
    end
  end
end
