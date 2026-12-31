BEGIN;
-- 0045_weekly_reports: who gets the weekly report mail. An account of the email login gets a row, turned on, the first
-- time it opens the app after this version, which tells its language and time zone; no row is made here, so nobody is
-- mailed before that. A row that is turned off is kept, so that the next visit does not turn it on again. last_week is the
-- Monday (YYYY-MM-DD) of the latest week that is done with: sent, or without practice.
CREATE TABLE "typle_weekly_reports" (
  "owner_id" text PRIMARY KEY REFERENCES "typle_auth_users" ("id") ON DELETE CASCADE ON UPDATE CASCADE,
  "enabled" boolean NOT NULL DEFAULT true,
  "locale" text NOT NULL,
  "time_zone" text NOT NULL,
  "stop_token" uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
  "last_week" text NOT NULL CHECK ("last_week" ~ '^\d{4}-\d{2}-\d{2}$'),
  "created_at" timestamptz NOT NULL DEFAULT now()
);
COMMIT;
