require "test_helper"
require "puma"
require "puma/configuration"
require "puma/server"
require "socket"

# config/puma.rb's limit of a body, on a Puma of its own with that configuration's limit: past it Puma answers by
# itself, before the app.
class BodyLimitTest < ActiveSupport::TestCase
  LIMIT = begin
    configuration = Puma::Configuration.new(config_files: [Rails.root.join("config/puma.rb").to_s])
    configuration.clamp
    configuration.options[:http_content_length_limit]
  end

  setup do
    @bodies = []
    app = lambda do |env|
      @bodies << env["rack.input"].read.bytesize
      [200, { "content-type" => "text/plain" }, ["app"]]
    end
    @server = Puma::Server.new(app, nil, http_content_length_limit: LIMIT, log_writer: Puma::LogWriter.null)
    @port = @server.add_tcp_listener("127.0.0.1", 0).addr[1]
    @server.run
  end

  teardown { @server.stop(true) }

  # The answer to a PUT whose head and body are written as given: [status, headers, body].
  def put(head, chunks)
    socket = TCPSocket.new("127.0.0.1", @port)
    socket.write("PUT /api/workspace HTTP/1.1\r\nHost: localhost\r\n#{head}\r\n\r\n")
    begin
      chunks.each { |chunk| socket.write(chunk) }
    rescue Errno::EPIPE, Errno::ECONNRESET
      # Puma answered and closed before the whole body was sent.
    end
    head, body = socket.read.split("\r\n\r\n", 2)
    lines = head.split("\r\n")
    [lines.first.split(" ", 3)[1].to_i, lines.drop(1).to_h { |line| line.downcase.split(": ", 2) }, body]
  rescue Errno::ECONNRESET
    flunk "the connection was reset before the answer was read"
  ensure
    socket&.close
  end

  test "the limit is above what the app takes, so the app still answers a body a little too large" do
    assert_equal 2 << 20, LIMIT
    assert_operator LIMIT, :>, ApplicationController::MAX_BODY_BYTES
  end

  test "a body up to the limit reaches the app" do
    status, _, body = put("Content-Length: #{LIMIT}\r\nConnection: close", ["x" * LIMIT])
    assert_equal [200, "app", [LIMIT]], [status, body, @bodies]
  end

  test "a Content-Length past the limit is answered 413 by Puma without the body being read or the app called" do
    status, headers, body = put("Content-Length: #{LIMIT + 1}", [])
    assert_equal [413, "Payload Too Large", "close"], [status, body, headers["connection"]]
    assert_empty @bodies
  end

  test "a chunked body is answered 413 once its chunks pass the limit" do
    chunk = "10000\r\n#{"x" * 0x10000}\r\n"
    status, _, body = put("Transfer-Encoding: chunked\r\nConnection: close", Array.new(LIMIT / 0x10000, chunk) + ["0\r\n\r\n"])
    assert_equal [200, "app", [LIMIT]], [status, body, @bodies]
    status, headers, body = put("Transfer-Encoding: chunked", Array.new(LIMIT / 0x10000, chunk) + ["1\r\nx\r\n"])
    assert_equal [413, "Payload Too Large", "close"], [status, body, headers["connection"]]
    assert_equal [LIMIT], @bodies
  end
end
