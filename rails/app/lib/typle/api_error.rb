module Typle
  # An APIError of Better Auth (@better-auth/core/error, thrown through better-call): an answer of status with the body
  # { message, code } as JSON.stringify writes it (APIError.from), code left out when there is none. better-call keeps
  # the cookies an endpoint set before it threw one (Auth::BaseController answers it so); any other failure is a 500
  # without a body or cookies.
  class ApiError < StandardError
    attr_reader :status, :code

    def initialize(status, message, code = nil)
      super(message)
      @status = status
      @code = code
    end

    # The body, without a newline (better-call writes JSON.stringify's bytes).
    def body
      text = %({"message":#{CookieCache.js_string(message)})
      text << %(,"code":#{CookieCache.js_string(code)}) if code
      text << "}"
    end
  end
end
