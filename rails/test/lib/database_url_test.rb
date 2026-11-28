require "test_helper"

class DatabaseUrlTest < ActiveSupport::TestCase
  test "a Neon URL is checked as node-postgres checks it: sslmode=require is verify-full" do
    url = Typle::DatabaseUrl.rewrite("postgresql://user:p%40ss@ep-x.ap-southeast-1.aws.neon.tech/neondb?sslmode=require&channel_binding=require")
    query = Rack::Utils.parse_query(URI.parse(url).query)
    assert_equal "verify-full", query["sslmode"]
    assert_equal "require", query["channel_binding"]
    assert_equal "/etc/ssl/certs/ca-certificates.crt", query["sslrootcert"]
    assert_equal "p%40ss", URI.parse(url).password
  end

  test "a local URL is left as it is, and the pool is the one of Next.js" do
    config = Typle::DatabaseUrl.config("postgres://typle:x@127.0.0.1:5433/typle")
    assert_equal "postgres://typle:x@127.0.0.1:5433/typle", config["url"]
    assert_equal 5, config["max_connections"]
    assert_equal 30, config["idle_timeout"]
    assert_equal 5, config["connect_timeout"]
    assert_equal({ "statement_timeout" => 5000 }, config["variables"])
  end

  test "a remote URL without an sslmode is verify-full, as one with require is" do
    ["postgres://u:p@db.example.com:5432/typle", "postgres://u:p@db.example.com/typle?sslmode=", "postgres://u:p@10.0.0.5/typle",
     "postgres://u:p@[2001:db8::1]/typle", "postgres://u:p@host.docker.internal/typle", "postgres://u:p@localhost.example.com/typle",
     "postgres:///typle?host=db.example.com", "postgres://localhost/typle?host=/tmp,db.example.com",
     "postgres://localhost/typle?hostaddr=192.0.2.1"].each do |remote|
      url = URI.parse(Typle::DatabaseUrl.rewrite(remote))
      query = URI.decode_www_form(url.query)
      assert_equal [["verify-full"]], query.select { |key, _| key == "sslmode" }.map { |_, value| [value] }, remote
      assert_equal "/etc/ssl/certs/ca-certificates.crt", query.assoc("sslrootcert").last, remote
      assert_equal URI.parse(remote).host, url.host, remote
      assert_equal URI.parse(remote).path, url.path, remote
    end
    kept = URI.decode_www_form(URI.parse(Typle::DatabaseUrl.rewrite("postgres://db.example.com/typle?application_name=a&sslrootcert=/r.pem")).query)
    assert_equal [%w[application_name a], %w[sslrootcert /r.pem], %w[sslmode verify-full]], kept
    with_env("PGSSLROOTCERT" => "/roots.pem") do
      assert_includes Typle::DatabaseUrl.rewrite("postgres://db.example.com/typle"), "sslrootcert=%2Froots.pem"
    end
  end

  test "a URL of this machine only, or one that says disable or allow, is left as it is" do
    ["postgres://typle:x@127.0.0.1:5433/typle", "postgres://typle:x@127.8.9.10/typle", "postgres://typle:x@localhost/typle",
     "postgres://typle:x@LOCALHOST:5432/typle?sslmode=", "postgres://typle:x@[::1]:5432/typle", "postgres:///typle",
     "postgres:///typle?host=/var/run/postgresql", "postgres://%2Fvar%2Frun%2Fpostgresql/typle",
     "postgres://localhost/typle?host=/tmp,127.0.0.1&hostaddr=::1",
     "postgres://u:p@db.example.com/typle?sslmode=disable", "postgres://u:p@db.example.com/typle?sslmode=allow",
     "postgres://u:p@db.example.com/typle?sslmode=verify-full"].each do |url|
      assert_equal url, Typle::DatabaseUrl.rewrite(url), url
    end
    assert_includes Typle::DatabaseUrl.rewrite("postgres://typle:x@127.0.0.1/typle?sslmode=require"), "sslmode=verify-full"
  end

  test "the URL is DATABASE_URL, else POSTGRES_URL, and TYPLE_TEST_DATABASE_URL in the tests" do
    assert_equal "postgres://a", Typle::DatabaseUrl.from_env({ "DATABASE_URL" => "postgres://a", "POSTGRES_URL" => "postgres://b" }, "production")
    assert_equal "postgres://b", Typle::DatabaseUrl.from_env({ "DATABASE_URL" => "", "POSTGRES_URL" => "postgres://b" }, "production")
    assert_equal "postgres://t", Typle::DatabaseUrl.from_env({ "DATABASE_URL" => "postgres://a", "TYPLE_TEST_DATABASE_URL" => "postgres://t" }, "test")
    assert_nil Typle::DatabaseUrl.from_env({}, "production")
  end
end
