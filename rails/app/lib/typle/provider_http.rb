require "net/http"

module Typle
  # The requests the logins send to their providers (GitHub, Sparklingstadt ID's discovery, key set and token endpoint),
  # as better-fetch and jose send them from Better Auth: each with a timeout on connecting and on reading, through no
  # proxy (Node's fetch reads no proxy settings), and with at most 1 MiB of the answer read (io.LimitReader of
  # server/internal/auth). A redirect is answered as it is, never followed (Net::HTTP follows none), unless follow
  # redirects is given (fetch's default, which discovery keeps).
  module ProviderHttp
    # What is read of an answer.
    LIMIT = 1 << 20
    # fetch's limit of redirects followed.
    MAX_REDIRECTS = 20

    # An answer: its status, its headers (names in lower case) and the body read.
    Answer = Struct.new(:status, :headers, :body) do
      def success? = status.between?(200, 299)

      def redirect? = [301, 302, 303, 307, 308].include?(status)

      # Whether better-fetch parses the answer as JSON: one without a Content-Type, or of a JSON media type (JSON_RE).
      def json? = headers["content-type"].to_s.empty? || JSON_TYPE.match?(headers["content-type"].split(";", 2).first.strip)
    end

    # better-fetch's JSON_RE.
    JSON_TYPE = %r{\Aapplication/(?:[\w!#$%&*.^`~-]*\+)?json\z}i

    module_function

    # A request of method to url with these headers and body, waiting at most timeout seconds to connect and as long for
    # each read. Raises for no answer (a refused connection, a timeout, a URL that is no http(s) URL).
    def request(method, url, timeout:, headers: {}, body: nil, follow: 0)
      uri = URI.parse(url)
      raise ArgumentError, "#{url} is no http(s) URL" unless %w[http https].include?(uri.scheme) && uri.host.present?

      http = Net::HTTP.new(uri.hostname, uri.port, nil)
      http.use_ssl = uri.scheme == "https"
      http.open_timeout = http.read_timeout = http.write_timeout = timeout
      http.max_retries = 0
      request = Net::HTTPGenericRequest.new(method, !body.nil?, true, uri.request_uri, headers)
      request.body = body unless body.nil?
      answer = http.start do
        http.request(request) do |response|
          data = +""
          response.read_body do |chunk|
            data << chunk
            break if data.bytesize >= LIMIT
          end
          return_answer = Answer.new(response.code.to_i, response.each_header.to_h, data.byteslice(0, LIMIT))
          break return_answer
        end
      end
      if follow.positive? && answer.redirect? && answer.headers["location"]
        return request(method, URI.join(url, answer.headers["location"]).to_s, timeout: timeout, headers: headers, body: body, follow: follow - 1)
      end
      answer
    end

    # JSON.parse of a body read as text: [value, true], or [nil, false] when it is not one JSON value.
    def parse_json(body)
      parsed = AuthBody.parse(body.to_s.b)
      parsed ? [parsed.value, true] : [nil, false]
    end
  end
end
