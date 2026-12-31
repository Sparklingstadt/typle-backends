require "base64"
require "openssl"
require "strscan"

module Typle
  # The session_data cookie: Better Auth's cookie cache (session.cookieCache in src/server/betterAuth.ts), with which
  # auth.api.getSession answers without the session row while the cookie lasts (server/internal/session/cache.go).
  # typle-r uses the "compact" strategy (setCookieCache and decodeCookieCache of better-auth/dist/cookies/index.mjs,
  # Better Auth 1.7.28):
  #
  #   base64url(JSON.stringify({ session: <payload>, expiresAt: <ms>, signature }))       without padding
  #   <payload>  = { session: <session row>, user: <user row>, updatedAt: <ms>, version: "1" }
  #   signature  = base64url(HMAC-SHA256(secret, JSON.stringify({ ...<payload>, expiresAt })))  without padding
  #
  # The rows are written as Better Auth's adapter gives them (transformOutput walks the table's fields in order, id last)
  # with their dates as toISOString writes them. The signature is made over the bytes written and checked over the bytes
  # received: JSON.stringify({...payload, expiresAt}) is the payload's JSON with ,"expiresAt":<ms> before its closing
  # brace, so the payload is never read and written again (which could change its keys' order or its escapes). A value
  # over 4 KB would be split into session_data.0, .1, ... (session-store.mjs); typle-r's rows are far smaller, so the
  # value is written whole, and a split one is not read (the session row is read instead).
  module CookieCache
    # A typle_auth_sessions row as the cookie cache holds it. The dates are Times; ip_address and user_agent may be nil.
    SessionRow = Struct.new(:id, :token, :user_id, :expires_at, :created_at, :updated_at, :ip_address, :user_agent, keyword_init: true)
    # A typle_auth_users row as the cookie cache holds it (parseUserOutput: every field of the user table).
    UserRow = Struct.new(:id, :name, :email, :email_verified, :image, :created_at, :updated_at, keyword_init: true)
    # What a session_data cookie holds: the session, its user, when it was written (ms since the epoch) and the cache's
    # version ("1", Better Auth's default).
    Payload = Struct.new(:session, :user, :updated_at, :version, keyword_init: true)

    # A row that JSON.stringify could write but that is not matched byte for byte here (a string that is not UTF-8, a date
    # past year 9999, which toISOString writes as +010000).
    class NotJson < StandardError; end

    # iso8601Regex of @better-auth/core/utils/json: the strings safeJSONParse revives as dates.
    ISO_DATE = /\A(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?Z\z/
    MAX_SAFE = (2**53) - 1
    URL_ALPHABET = ("A".."Z").to_a + ("a".."z").to_a + ("0".."9").to_a + %w[- _]
    STANDARD_ALPHABET = URL_ALPHABET[0, 62] + %w[+ /]
    URL_DIGITS = URL_ALPHABET.each_with_index.to_h.freeze
    STANDARD_DIGITS = STANDARD_ALPHABET.each_with_index.to_h.freeze

    # The tokens of strict JSON (RFC 8259), which JSON.parse reads and Ruby's parser would read more loosely (comments).
    WHITE = /[ \t\n\r]*/
    STRING = /"(?:[^"\\\x00-\x1f]|\\(?:["\\\/bfnrt]|u\h{4}))*"/
    SCALAR = /-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|true|false|null/
    MAX_DEPTH = 64

    module_function

    # The session_data value setCookieCache writes for payload at now, lasting max_age seconds (60 when it is not
    # positive, as `options.maxAge || 60`). A version left out or empty is "1", and an updatedAt left out (or 0) is now.
    # Raises NotJson for a row it cannot write as JSON.stringify would.
    def encode(payload, secret, max_age, now)
      version = payload.version.to_s.empty? ? "1" : payload.version
      updated_at = payload.updated_at.to_i.zero? ? millis(now) : payload.updated_at
      max_age = 60 unless max_age.positive?
      expires_at = millis(now) + (max_age * 1000).to_i
      inner = "{#{rows(payload)},\"updatedAt\":#{updated_at},\"version\":#{js_string(version)}}"
      outer = %({"session":#{inner},"expiresAt":#{expires_at},"signature":"#{signature(secret, inner, expires_at)}"})
      Base64.urlsafe_encode64(outer, padding: false)
    end

    # The JSON get-session answers with for payload's session and user: {"session":<row>,"user":<row>}, the rows as the
    # cookie cache holds them (parseSessionOutput and parseUserOutput keep every field).
    def output(payload) = "{#{rows(payload)}}"

    # The JSON get-session answers with for a payload decode gave back: the rows as parseCookieCachePayload's zod schemas
    # (sessionSchema and userSchema of @better-auth/core/db, z.looseObject) give them back, not as they were written:
    # the schemas' fields in their order (id, createdAt, updatedAt, then the table's others), the email in lower case
    # (z.string().transform(toLowerCase)), and a createdAt or updatedAt the cache left out made at now
    # (z.date().default(() => new Date())); getSession only spreads them (better-auth/dist/api/routes/session.mjs, the
    # cookie cache's branch). Better Auth itself writes every field, so only the order and the lower case are ever seen.
    # A nullish field left out is written null here (zod leaves it out), and members the schemas do not know are not
    # written (zod's loose object keeps them): neither is in a cache Better Auth writes.
    def cached_output(payload, now)
      s = payload.session
      u = payload.user
      date = ->(time) { js_date(time || now) }
      %({"session":{"id":#{js_string(s.id)},"createdAt":#{date.(s.created_at)},"updatedAt":#{date.(s.updated_at)},) +
        %("userId":#{js_string(s.user_id)},"expiresAt":#{js_date(s.expires_at)},"token":#{js_string(s.token)},) +
        %("ipAddress":#{nullable(s.ip_address)},"userAgent":#{nullable(s.user_agent)}},) +
        %("user":{"id":#{js_string(u.id)},"createdAt":#{date.(u.created_at)},"updatedAt":#{date.(u.updated_at)},) +
        %("email":#{js_string(u.email.downcase)},"emailVerified":#{u.email_verified ? "true" : "false"},) +
        %("name":#{js_string(u.name)},"image":#{nullable(u.image)}}})
    end

    # A session_data value as getSession uses it: decodeCookieCache (base64url, the compact JSON, its signature under
    # secret and the payload's shape), then the cache's end and the session's end, each over once before now
    # (expiresAt < now). The value is URL-decoded first as better-call's getCookie decodes it. Whether the cache is of the
    # session the session_token cookie names is the caller's to check. nil for any value Better Auth would not answer
    # from, and for an empty secret.
    def decode(value, secret, now)
      return nil if secret.to_s.empty? || value.to_s.empty?

      data = base64_decode(Sessions.decode_uri_component(value))&.force_encoding(Encoding::UTF_8)
      return nil unless data&.valid_encoding?

      # parseCompactCookieCache: session an object, expiresAt a number, signature a string. Keys are read exactly, the
      # last of a repeated key winning as in JSON.parse.
      outer = members(data) or return nil
      inner = outer["session"]
      expires_at = safe_integer(outer["expiresAt"])
      signature = outer["signature"]&.start_with?('"') ? parse_scalar(outer["signature"]) : nil
      return nil unless inner&.start_with?("{") && expires_at && signature.is_a?(String)

      sent = base64_decode(signature)
      want = OpenSSL::HMAC.digest("SHA256", secret, signed_text(inner, expires_at))
      return nil unless sent && sent.bytesize == want.bytesize && OpenSSL.fixed_length_secure_compare(sent, want)

      payload = parse_payload(inner) or return nil
      # getSession: a cache of another version, or one whose own end or whose session's end has passed, is not used.
      ms = millis(now)
      return nil if payload.version != "1" || expires_at < ms || millis(payload.session.expires_at) < ms

      payload
    end

    # base64Url.decode of @better-auth/utils: up to the first "=", in the URL alphabet when the text has a "-" or "_" and
    # in the standard one otherwise, the bits that make no whole byte dropped. nil for a character of neither alphabet.
    def base64_decode(text)
      text = text[0, text.index("=")] if text.include?("=")
      digits = text.include?("-") || text.include?("_") ? URL_DIGITS : STANDARD_DIGITS
      buffer = 0
      bits = 0
      bytes = []
      text.each_char do |char|
        digit = digits[char] or return nil
        buffer = ((buffer << 6) | digit) & 0xFFFF
        bits += 6
        next if bits < 8

        bits -= 8
        bytes << ((buffer >> bits) & 255)
      end
      bytes.pack("C*")
    end

    # text as JSON.stringify writes a string: only " and \ escaped besides the controls below U+0020, which are \b \f \n
    # \r \t or a lowercase \u00xx; < > & / U+2028 U+2029 and DEL as they are. Ruby's JSON.generate writes strings so as
    # long as script_safe is off (its default; cookie_cache_test.rb checks each case).
    def js_string(text)
      raise NotJson, "not a string" unless text.is_a?(String)

      text = text.dup.force_encoding(Encoding::UTF_8) unless text.encoding == Encoding::UTF_8
      raise NotJson, "not UTF-8" unless text.valid_encoding?

      JSON.generate(text, script_safe: false, ascii_only: false)
    end

    # time as Date's toISOString writes it, quoted: UTC to the millisecond (truncated, as a Date holds no more).
    def js_date(time)
      raise NotJson, "not a date" unless time.is_a?(Time)

      time = time.getutc
      raise NotJson, "year out of range" unless time.year.between?(0, 9999)

      %("#{time.strftime("%Y-%m-%dT%H:%M:%S.%LZ")}")
    end

    # Milliseconds since the epoch (Date.now, Date#getTime), truncated.
    def millis(time) = (time.to_r * 1000).floor

    # A user row as an answer of Better Auth has it (parseUserOutput).
    def user_output(u)
      %({"name":#{js_string(u.name)},"email":#{js_string(u.email)},"emailVerified":#{u.email_verified ? "true" : "false"},) +
        %("image":#{nullable(u.image)},"createdAt":#{js_date(u.created_at)},"updatedAt":#{js_date(u.updated_at)},"id":#{js_string(u.id)}})
    end

    # "session":{...},"user":{...}, each row's fields in the order the adapter gives them.
    def rows(payload)
      s = payload.session
      %("session":{"expiresAt":#{js_date(s.expires_at)},"token":#{js_string(s.token)},"createdAt":#{js_date(s.created_at)},) +
        %("updatedAt":#{js_date(s.updated_at)},"ipAddress":#{nullable(s.ip_address)},"userAgent":#{nullable(s.user_agent)},) +
        %("userId":#{js_string(s.user_id)},"id":#{js_string(s.id)}},) +
        %("user":#{user_output(payload.user)})
    end

    def nullable(text) = text.nil? ? "null" : js_string(text)

    # The HMAC of JSON.stringify({ ...payload, expiresAt }) under secret in base64url without padding.
    def signature(secret, payload, expires_at)
      Base64.urlsafe_encode64(OpenSSL::HMAC.digest("SHA256", secret, signed_text(payload, expires_at)), padding: false)
    end

    # payload is an object's JSON as JSON.stringify wrote it (which JSON.parse and JSON.stringify give back as it is):
    # spreading it and adding expiresAt writes the same object with ,"expiresAt":<ms> before its closing brace.
    def signed_text(payload, expires_at)
      field = "\"expiresAt\":#{expires_at}}"
      payload == "{}" ? "{#{field}" : "#{payload.delete_suffix("}")},#{field}"
    end

    # A JSON number that is a safe integer, written as JSON.stringify writes it back.
    def safe_integer(raw)
      return nil unless raw&.match?(/\A-?[0-9]+\z/)

      n = raw.to_i
      n.to_s == raw && n.abs <= MAX_SAFE ? n : nil
    end

    # parseCookieCachePayload (cookies/cache.mjs, with the session and user schemas of @better-auth/core/db): the session's
    # id, userId, token and expiresAt, its user's id, email and name, the updatedAt number and an optional version, each of
    # its type; dates are ISO strings (revived by safeJSONParse); other fields are allowed.
    def parse_payload(raw)
      fields = members(raw) or return nil
      updated_at = number(fields["updatedAt"])
      version = fields.key?("version") ? string(fields["version"]) : "1"
      session = fields["session"]&.then { |text| members(text) }
      user = fields["user"]&.then { |text| members(text) }
      return nil if updated_at.nil? || version.nil? || session.nil? || user.nil?

      session_row = SessionRow.new(
        id: string(session["id"]), user_id: string(session["userId"]), token: string(session["token"]), expires_at: date(session["expiresAt"]),
        created_at: optional_date(session, "createdAt"), updated_at: optional_date(session, "updatedAt"),
        ip_address: nullable_string(session, "ipAddress"), user_agent: nullable_string(session, "userAgent"),
      )
      user_row = UserRow.new(
        id: string(user["id"]), email: string(user["email"]), name: string(user["name"]), image: nullable_string(user, "image"),
        created_at: optional_date(user, "createdAt"), updated_at: optional_date(user, "updatedAt"),
        email_verified: user.key?("emailVerified") ? { "true" => true, "false" => false }.fetch(user["emailVerified"], :refused) : false,
      )
      required = [session_row.id, session_row.user_id, session_row.token, session_row.expires_at, user_row.id, user_row.email, user_row.name]
      checked = [session_row.created_at, session_row.updated_at, session_row.ip_address, session_row.user_agent,
                 user_row.image, user_row.created_at, user_row.updated_at, user_row.email_verified]
      return nil if required.any?(&:nil?) || checked.include?(:refused)

      Payload.new(session: session_row, user: user_row, updated_at: updated_at.is_a?(Float) ? updated_at.to_i : updated_at,
                  version: version.empty? ? "1" : version) # session.version || "1"
    end

    def number(raw)
      value = raw && parse_scalar(raw)
      value.is_a?(Numeric) ? value : nil
    end

    def string(raw)
      value = raw&.start_with?('"') ? parse_scalar(raw) : nil
      value.is_a?(String) ? value : nil
    end

    # A string that may be null or left out (z.string().nullish()): nil then, :refused for any other value.
    def nullable_string(fields, key)
      return nil if !fields.key?(key) || fields[key] == "null"

      string(fields[key]) || :refused
    end

    # A date that may be left out (z.date().default(...)): nil then, :refused for a value that is not one.
    def optional_date(fields, key)
      return nil unless fields.key?(key)

      date(fields[key]) || :refused
    end

    # An ISO date string, as a Time to the millisecond; nil for a string iso8601Regex does not match, and for a day or a
    # time of day that does not exist (as Go's time.Parse refuses it; a value Better Auth wrote never has one).
    def date(raw)
      text = string(raw) or return nil
      match = ISO_DATE.match(text) or return nil
      year, month, day, hour, minute, second = match.captures.first(6).map(&:to_i)
      return nil unless Date.valid_date?(year, month, day, Date::GREGORIAN) && hour < 24 && minute < 60 && second < 60

      Time.at(Time.utc(year, month, day, hour, minute, second).to_i, match[7].to_s[0, 3].ljust(3, "0").to_i, :millisecond, in: "UTC")
    end

    # A JSON scalar (a string, number or literal) as JSON.parse reads it; nil when it does not read.
    def parse_scalar(raw)
      JSON.parse(raw)
    rescue JSON::ParserError, EncodingError
      nil
    end

    # The members of a JSON object, each key (as JSON.parse reads it) to its value's JSON text exactly as it was received,
    # the last of a repeated key winning; nil when text is not one strict JSON object.
    def members(text)
      scanner = StringScanner.new(text)
      scanner.skip(WHITE)
      fields = {}
      return nil unless object(scanner, text, fields, 0)

      scanner.skip(WHITE)
      scanner.eos? ? fields : nil
    end

    # Reads an object at the scanner, keeping its members in fields when fields is given; false when it is not one.
    def object(scanner, text, fields, depth)
      return false if depth > MAX_DEPTH || !scanner.skip(/\{/)

      scanner.skip(WHITE)
      return true if scanner.skip(/\}/)

      loop do
        key = scanner.scan(STRING) or return false
        scanner.skip(WHITE)
        return false unless scanner.skip(/:/)

        scanner.skip(WHITE)
        start = scanner.pos
        return false unless value(scanner, text, depth + 1)

        if fields
          name = parse_scalar(key)
          return false unless name.is_a?(String)

          fields[name] = text.byteslice(start, scanner.pos - start)
        end
        scanner.skip(WHITE)
        return true if scanner.skip(/\}/)
        return false unless scanner.skip(/,/)

        scanner.skip(WHITE)
      end
    end

    def value(scanner, text, depth)
      case scanner.peek(1)
      when "{" then object(scanner, text, nil, depth)
      when "[" then array(scanner, text, depth)
      when '"' then !scanner.skip(STRING).nil?
      else !scanner.skip(SCALAR).nil?
      end
    end

    def array(scanner, text, depth)
      return false if depth > MAX_DEPTH

      scanner.skip(/\[/)
      scanner.skip(WHITE)
      return true if scanner.skip(/\]/)

      loop do
        return false unless value(scanner, text, depth + 1)

        scanner.skip(WHITE)
        return true if scanner.skip(/\]/)
        return false unless scanner.skip(/,/)

        scanner.skip(WHITE)
      end
    end
  end
end
