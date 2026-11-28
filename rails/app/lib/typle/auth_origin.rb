module Typle
  # The origins Better Auth compares and the redirects it trusts, with typle-r's trusted origins (AUTH_URL's origin
  # only: trustedOrigins in src/server/betterAuth.ts; BETTER_AUTH_TRUSTED_ORIGINS is not set by typle-r):
  # matchesOriginPattern and isSafeRelativeURL of better-auth/dist/auth/trusted-origins.mjs (normalizedOrigin,
  # whatwgOrigin, trustedRedirect and safeRelativeURL of server/internal/web/auth_body.go and auth_signout.go).
  module AuthOrigin
    # CONTROL_CHARACTER_PATTERN: U+0000 to U+001F and U+007F to U+009F.
    CONTROL = /[\u0000-\u001f\u007f-\u009f]/
    # ENCODED_PATH_SEPARATOR_PATTERN: an encoded / or \.
    ENCODED_SEPARATOR = /%2f|%5c/i

    module_function

    # new URL(raw).origin of an http or https URL, read as the URL standard reads it: without the leading and trailing
    # spaces and control characters, without tabs and newlines, with \ as /, and with any slashes after the scheme (or
    # none) taken as the two before the host; lower case, without the default port. nil for any other text (a path,
    # another scheme, no host, "null").
    def of(raw)
      raw = raw.to_s.gsub(/\A[\u0000- ]+|[\u0000- ]+\z/, "").delete("\t\n\r")
      scheme, rest = raw.split(":", 2)
      return nil if rest.nil? || !%w[http https].include?(scheme.downcase)

      LoginSettings.origin_of("#{scheme.downcase}://#{rest.tr("\\", "/").sub(%r{\A/+}, "")}")&.first
    end

    # isTrustedOrigin(raw, { allowRelativePaths: true }) (originCheckMiddleware's redirects): a text starting with / must
    # be a safe path of this site; any other must be a URL at origin.
    def trusted_redirect?(raw, origin)
      return safe_relative?(raw) if raw.start_with?("/")

      found = of(raw)
      !found.nil? && found == origin
    end

    # isSafeRelativeURL: a path from the root that no browser or router could read as another host (not //, no
    # backslash, no control character, no encoded / or \ before the query). Such a path always resolves to the same
    # origin, which is the rest of its check.
    def safe_relative?(value)
      return false if !value.start_with?("/") || value.start_with?("//") || value.include?("\\") || CONTROL.match?(value)

      !ENCODED_SEPARATOR.match?(value.split(/[?#]/, 2).first.to_s)
    end
  end
end
