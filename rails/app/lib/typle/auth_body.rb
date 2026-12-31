module Typle
  # The body of an /api/auth POST, read as better-call reads it for Better Auth's router (getBody of better-call/dist/
  # utils.mjs, with allowedMediaTypes ["application/json"] as the router of better-auth/dist/api/index.mjs sets it;
  # sign-up/email and sign-in/email also take a form), and the values originCheckMiddleware and the endpoints' zod schemas look at
  # in it (server/internal/web/auth_body.go). defined? is false when there was no body (undefined); value is then nil, as
  # it is for JSON null. raw is the text JSON.parse read (UTF-8, without a byte order mark), for an endpoint that needs
  # an object's members in their order.
  class AuthBody
    BOM = "\xEF\xBB\xBF".b.freeze
    # A \u escape of UTF-16: a high surrogate followed by a low one (kept), a lone surrogate (made U+FFFD), or any other
    # escape (kept, so that the backslash of \\ is never read as the start of the next escape).
    ESCAPES = /\\u(?:d[89ab]\h\h\\ud[c-f]\h\h|(d[89a-f]\h\h))|\\./i

    attr_reader :value, :raw

    def initialize(defined, value, raw)
      @defined = defined
      @value = value
      @raw = raw
    end

    def defined? = @defined

    # The body's members when it is a JSON object, nil for any other body.
    def object = value.is_a?(Hash) ? value : nil

    # getBody: a Content-Type other than application/json (its media type, in any case) is 415, and so is a body without
    # one unless the body is empty (then the body is undefined: Next.js gives every POST a body stream, so an empty one is
    # read and found empty); JSON that does not parse is 400. content_type is the header as it was received (nil when
    # there was none); data are the body's bytes. With form an application/x-www-form-urlencoded body is taken too, as an
    # object of texts (the last of a repeated name wins).
    def self.read(content_type, data, form: false)
      content_type = content_type.to_s
      media_type = content_type.downcase.split(";", 2).first.to_s.strip
      return new(true, form_fields(data), nil) if form && media_type == FORM

      if media_type != "application/json"
        return new(false, nil, nil) if content_type.empty? && data.empty?

        message = content_type.empty? ? "Content-Type is required." : %(Content-Type "#{content_type}" is not allowed.)
        raise ApiError.new(415, "#{message} Allowed types: #{"#{FORM}, " if form}application/json", "UNSUPPORTED_MEDIA_TYPE")
      end
      parse(data) || raise(ApiError.new(400, "Invalid JSON in request body", "BAD_REQUEST"))
    end

    FORM = "application/x-www-form-urlencoded".freeze

    def self.form_fields(data)
      text = data.dup.force_encoding(Encoding::UTF_8).scrub("\u{FFFD}")
      text.split("&").reject(&:empty?).to_h { |pair| pair.partition("=").values_at(0, 2).map { |part| decode_form_component(part) } }
    end

    # JSON.parse of request.json(): the bytes decoded as UTF-8 (a leading byte order mark dropped, malformed bytes as
    # U+FFFD), then strict JSON (RFC 8259, as Ruby's parser reads it by default: no comments, no trailing commas), a
    # repeated key keeping its last value. A lone surrogate, which a JavaScript string can hold and a Ruby one cannot, is
    # read as U+FFFD (as Go's encoding/json reads it). nil when the text is no JSON.
    def self.parse(data)
      data = data.b
      data = data.byteslice(BOM.bytesize..) if data.start_with?(BOM)
      text = data.force_encoding(Encoding::UTF_8).scrub("\u{FFFD}")
      text = text.gsub(ESCAPES) { |escape| $1 ? "\\ufffd" : escape }
      new(true, JSON.parse(text, allow_duplicate_key: true, allow_nan: false), text)
    rescue JSON::ParserError
      nil
    end

    # JavaScript's truthiness of a JSON value (nil for undefined and null).
    def self.truthy?(value)
      case value
      when nil, false then false
      when String then !value.empty?
      when Numeric then !value.zero? # A number out of a double's range is ±Infinity, which is truthy.
      else true
      end
    end

    # The type zod names for a JSON value: undefined (nil when not defined), null, boolean, number, string, array or
    # object.
    def self.js_type(value, defined: true)
      case value
      when nil then defined ? "null" : "undefined"
      when true, false then "boolean"
      when Numeric then "number"
      when String then "string"
      when Array then "array"
      else "object"
      end
    end

    # better-call's query[name] for a query string: nil (undefined) when absent, the string when given once and an array
    # of them when repeated, read as URLSearchParams reads the query (queryValue).
    def self.query_value(query, name)
      values = query.to_s.split("&").filter_map do |pair|
        next if pair.empty?

        key, value = pair.split("=", 2)
        decode_form_component(value.to_s) if decode_form_component(key) == name
      end
      values.size > 1 ? values : values.first
    end

    # application/x-www-form-urlencoded's decoding of a name or value: + is a space, %XX a byte (a % without two hex
    # digits stays as it is), and the bytes UTF-8 with malformed ones as U+FFFD (DecodeFormComponent of
    # server/internal/auth/social.go).
    def self.decode_form_component(text)
      text = text.tr("+", " ")
      return text unless text.include?("%")

      text.b.gsub(/%(\h\h)/n) { $1.hex.chr }.force_encoding(Encoding::UTF_8).scrub("\u{FFFD}")
    end
  end
end
