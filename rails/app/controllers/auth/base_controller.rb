# What the /api/auth paths share (server/internal/web/web.go, New): each request is checked against the paths typle-r's
# authPaths plugin allows (Typle::AuthPaths.allowed?, with the request's path as it was received), and any other is a
# 404 notFound as refuse of src/server/response.ts answers it. Better Auth's own answers are not ApplicationController's
# reply (no newline, no Vary), and a failure it does not turn into an APIError is a 500 without a body or cookies
# (better-call's router), not ApplicationController's 503.
module Auth
  class BaseController < ApplicationController
    before_action :require_allowed_path

    rescue_from StandardError do |error|
      Typle::Report.failure(request, error, "auth.#{controller_name}.#{action_name}")
      response.headers.delete("Set-Cookie")
      head 500
    end

    # Every /api/auth path that no route of an allowed one takes: the paths authPaths refuses, and the allowed paths by
    # another method. An allowed path whose handler is not written yet is refused the same way.
    def not_found
      refuse(404, "notFound")
    end

    private

    def require_allowed_path
      settings = login_settings
      return if Typle::AuthPaths.allowed?(request.request_method, request.path, settings.local_login, settings.demo_login)

      not_found
    end
  end
end
