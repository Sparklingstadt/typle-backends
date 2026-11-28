require "socket"

# A tiny HTTP/1.1 server on 127.0.0.1 for the tests that need a provider to talk to (httptest.NewServer of the Go
# tests): Ruby 3.4 bundles no WEBrick and no gem is added for it. Each connection is served on its own thread, one
# request per connection (Connection: close). The handler is called with a Request and answers [status, headers, body].
class FakeHttp
  Request = Struct.new(:method, :path, :query, :headers, :body, keyword_init: true)

  attr_reader :url, :requests

  def initialize(&handler)
    @handler = handler
    @requests = []
    @lock = Mutex.new
    @server = TCPServer.new("127.0.0.1", 0)
    @url = "http://127.0.0.1:#{@server.addr[1]}"
    @thread = Thread.new do
      loop do
        client = @server.accept
        Thread.new(client) { |socket| serve(socket) }
      end
    rescue IOError, Errno::EBADF
      nil
    end
  end

  # How many requests were served.
  def hits = @requests.size

  def close
    @server.close
    @thread.join(1)
  end

  private

  def serve(socket)
    line = socket.gets("\r\n").to_s
    method, target = line.split(" ", 3)
    headers = {}
    while (header = socket.gets("\r\n")) && header != "\r\n"
      name, value = header.chomp("\r\n").split(":", 2)
      headers[name.downcase] = value.to_s.strip
    end
    body = socket.read(headers["content-length"].to_i).to_s
    path, query = target.to_s.split("?", 2)
    request = Request.new(method: method, path: path, query: query.to_s, headers: headers, body: body)
    status, answer_headers, answer = @lock.synchronize do
      @requests << request
      @handler.call(request)
    end
    answer = answer.to_s.b
    out = +"HTTP/1.1 #{status} Fake\r\n"
    answer_headers.to_h.each { |name, value| out << "#{name}: #{value}\r\n" }
    out << "Content-Length: #{answer.bytesize}\r\nConnection: close\r\n\r\n"
    socket.write(out.b + answer)
  rescue StandardError
    nil
  ensure
    socket.close
  end
end
