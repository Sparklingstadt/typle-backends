module Typle
  # The issues an endpoint's body schema (zod) finds, as better-call's runValidation answers them: each
  # "[body.<path>] <message>", joined by "; ", in a 400 VALIDATION_ERROR (validation of server/internal/web/auth_body.go).
  class AuthValidation
    attr_reader :issues

    def initialize
      @issues = []
    end

    def add(path, message)
      at = path.to_s.empty? ? "body" : "body.#{path}"
      issues << "[#{at}] #{message}"
    end

    # z.string() or z.boolean() (want "string" or "boolean") of an optional member: absent is fine.
    def expect(fields, name, want)
      return unless fields.key?(name)

      got = AuthBody.js_type(fields[name])
      add(name, "Invalid input: expected #{want}, received #{got}") if got != want
    end

    # z.object(...) of the whole body: undefined is fine only when the object is optional. Whether its members are to be
    # looked at.
    def expect_object(body, optional:)
      return true if optional && !body.defined?

      got = AuthBody.js_type(body.value, defined: body.defined?)
      return true if got == "object"

      add(nil, "Invalid input: expected object, received #{got}")
      false
    end

    # Raises the 400 of a body the schema refuses.
    def check!
      raise ApiError.new(400, issues.join("; "), "VALIDATION_ERROR") unless issues.empty?
    end
  end
end
