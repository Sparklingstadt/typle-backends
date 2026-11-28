# GET /api/demo/reset (answerDemoReset of src/server/demoReset.ts; server/internal/web/demo_reset.go), which Vercel Cron
# calls with `Authorization: Bearer <CRON_SECRET>`: 401 without that secret, 404 while the demo login is off, else the
# reset (Typle::DemoReset.reset) and the revision it saved. Other methods are 405 (config/routes.rb).
class DemoController < ApplicationController
  def reset
    settings = login_settings
    return refuse(401, "loginRequired") unless cron_authorized?(Typle::Js.header(request.headers["Authorization"]), settings.cron_secret)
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

  private

  # cronAuthorized: whether authorization is `Bearer <secret>`, compared in constant time. A blank secret matches nothing.
  def cron_authorized?(authorization, secret)
    return false if secret.to_s.empty? || authorization.to_s.empty?

    given = authorization.b
    wanted = "Bearer #{secret}".b
    given.bytesize == wanted.bytesize && OpenSSL.fixed_length_secure_compare(given, wanted)
  end
end
