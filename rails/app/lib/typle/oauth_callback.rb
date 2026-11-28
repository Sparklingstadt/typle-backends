module Typle
  # What the OAuth callback (GET /api/auth/callback/<provider>, callbackOAuth of better-auth/dist/api/routes/
  # callback.mjs) needs besides the providers: its error codes, the error page's URL with them, and the account's scope
  # (server/internal/auth/callback.go).
  module OAuthCallback
    # The codes a failed callback sends the browser back with (?error=<code>): OAUTH_CALLBACK_ERROR_CODES of
    # better-auth/dist/oauth2/errors.mjs, the state's (parseState of better-auth/dist/oauth2/state.mjs), and those
    # handleOAuthUserInfo returns as text with its spaces made underscores.
    STATE_NOT_FOUND = "state_not_found".freeze
    STATE_MISMATCH = "state_mismatch".freeze
    INTERNAL_SERVER_ERROR = "internal_server_error".freeze
    INVALID_CALLBACK_REQUEST = "invalid_callback_request".freeze
    NO_CODE = "no_code".freeze
    PROVIDER_NOT_FOUND = "oauth_provider_not_found".freeze
    ISSUER_MISMATCH = "issuer_mismatch".freeze
    INVALID_CODE = "invalid_code".freeze
    NONCE_BINDING_MISSING = "nonce_binding_missing".freeze
    UNABLE_TO_GET_USER_INFO = "unable_to_get_user_info".freeze
    NO_CALLBACK_URL = "no_callback_url".freeze
    ACCOUNT_NOT_LINKED = "account_not_linked".freeze # "account not linked"
    UNABLE_TO_LINK_ACCOUNT = "unable_to_link_account".freeze # "unable to link account": an account row of no user
    UNABLE_TO_CREATE_USER = "unable_to_create_user".freeze # "unable to create user"

    # The names of the callback's query schema: each an optional string.
    PARAMS = %w[code error device_id error_description state user iss].freeze

    # The origin appendQueryParams resolves a path against.
    REFERENCE = "http://url-reference.invalid".freeze

    module_function

    # appendQueryParams of @better-auth/core/utils/url: input (a path of this site, or an absolute URL) with params
    # ([[name, value], ...]) added to its query after what is there, written as URLSearchParams writes them. An http(s)
    # URL is normalized as the URL parser does (the host in lower case, the default port dropped, dot segments resolved,
    # an empty path made /, a backslash of the path a slash). A path starting // or /\, or a text that is no URL, is a
    # TypeError: ArgumentError here.
    def append_query_params(input, params)
      raise ArgumentError, "expected an absolute or root-relative URL" if input.start_with?("//", "/\\")

      relative = input.start_with?("/")
      target = relative ? REFERENCE + input : input
      rest, hash, fragment = target.partition("#")
      path, question, query = rest.partition("?")
      scheme = path[/\A([A-Za-z][A-Za-z0-9+.-]*):/, 1]&.downcase
      raise ArgumentError, "#{input.inspect} is no URL" if scheme.nil?

      if %w[http https].include?(scheme)
        # The URL parser's path percent-encode set: controls, space, " < > ` { } and what is not ASCII.
        uri = URI.parse(path.tr("\\", "/").b.gsub(/[^\x21-\x7E]|["<>`{}]/n) { |byte| format("%%%02X", byte.ord) })
        raise ArgumentError, "#{input.inspect} is no URL" if uri.host.to_s.empty?

        port = uri.port == uri.default_port ? "" : ":#{uri.port}"
        resolved = URI.parse("http://x").merge(uri.path.empty? ? "/" : uri.path).path
        path = "#{scheme}://#{uri.userinfo ? "#{uri.userinfo}@" : ""}#{uri.host.downcase}#{port}#{resolved}"
      end
      raise ArgumentError, "expected an absolute or root-relative URL" if relative && !path.start_with?("#{REFERENCE}/")

      added = Social.encode_form(params)
      query = question.empty? ? "" : query
      unless added.empty?
        query = query.empty? ? added : "#{query}#{query.end_with?("&") ? "" : "&"}#{added}"
      end
      out = "#{path}#{query.empty? ? "" : "?#{query}"}#{hash}#{fragment}"
      relative ? out.delete_prefix(REFERENCE) : out
    rescue URI::Error
      raise ArgumentError, "#{input.inspect} is no URL"
    end

    # The scope column of a new account row: tokens.scopes?.join(","), where scopes is parseScopeField of the token
    # answer's scope (an array's strings, trimmed, without empty ones; or a string split at white space).
    def token_scope(answer)
      scope = answer.is_a?(Hash) ? answer["scope"] : nil
      case scope
      when Array then scope.grep(String).map { |item| Js.trim(item) }.reject(&:empty?).join(",")
      when String then Js.trim(scope).split(/#{Js::SPACE}+/o).reject(&:empty?).join(",")
      else ""
      end
    end
  end
end
