module Typle
  # Putting the shared demo account back to its sample, every day at 4:00 in Japan (vercel.json's cron calls
  # GET /api/demo/reset at 19:00 UTC), as src/server/demoReset.ts does (server/internal/web/demo_reset.go).
  module DemoReset
    # ATTEMPTS: how many times a reset is tried when a visitor's save comes between its read and its write.
    ATTEMPTS = 3

    module_function

    # resetDemoWorkspace: writes the sample (Typle::DemoWorkspace) over the demo account's workspace as a save would, so
    # that its records become the sample's, and the revision goes up, never back to 1, so that a screen still open on
    # the old data gets a conflict and reads it again. The live sessions are left alone (a visitor stays signed in and
    # sees the sample on the next read); ended ones are deleted, as Better Auth deletes one only when it is read again
    # and the demo's are many and short. Returns the revision it saved.
    def reset(now = Time.now)
      owner = MadeUpLogins::DEMO_USER.id
      AuthSession.delete_ended(owner, now)
      change = DemoWorkspace.build(now)
      attempt = 1
      begin
        saved = WorkspaceStore.read(owner)
        WorkspaceStore.write(owner, saved&.revision || 0, change).revision
      rescue Conflict
        raise if attempt >= ATTEMPTS

        attempt += 1
        retry
      end
    end

    # What the demo login calls when it makes the demo user (the `created` of demoLogin in src/server/betterAuth.ts): the
    # demo account gets its sample without waiting for the day's reset.
    def created = reset(Time.now)
  end
end
