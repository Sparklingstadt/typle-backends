# GET /api/demo/reset (answerDemoReset of src/server/demoReset.ts; server/internal/web/demo_reset.go), which Vercel Cron
# calls with `Authorization: Bearer <CRON_SECRET>`: 401 without that secret, 404 while the demo login is off, else the
# reset (Typle::DemoReset.reset) and the revision it saved. Other methods are 405 (config/routes.rb).
class DemoController < ApplicationController
  def reset
    settings = login_settings
    return refuse(401, "loginRequired") unless settings.cron?(Typle::Js.header(request.headers["Authorization"]))
    return refuse(404, "notFound") unless settings.demo_login

    revision = begin
      raise "no database to reset the demo in" unless Typle::DatabaseUrl.configured?

      Typle::DemoReset.reset(Time.now)
    rescue StandardError => e
      Typle::Report.failure(request, e, "demo.reset")
      return refuse(503, "databaseUnavailable")
    end
    reply(200, { "revision" => revision })
  end
end
