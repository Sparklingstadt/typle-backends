<?php

namespace Tests\Lib;

use App\Typle\DatabaseUrl;
use Tests\TestCase;

class DatabaseUrlTest extends TestCase
{
    public function test_a_neon_url_is_checked_as_node_postgres_checks_it(): void
    {
        $url = DatabaseUrl::rewrite('postgresql://user:p%40ss@ep-x.ap-southeast-1.aws.neon.tech/neondb?sslmode=require&channel_binding=require');
        parse_str((string) parse_url($url, PHP_URL_QUERY), $query);
        $this->assertSame('verify-full', $query['sslmode']);
        $this->assertSame('require', $query['channel_binding']);
        $this->assertSame('/etc/ssl/certs/ca-certificates.crt', $query['sslrootcert']);
        $this->assertSame('p%40ss', parse_url($url, PHP_URL_PASS));

        $config = DatabaseUrl::config('postgresql://user:p%40ss@ep-x.ap-southeast-1.aws.neon.tech/neondb?sslmode=require&channel_binding=require');
        $this->assertSame('p@ss', $config['password']);
        $this->assertSame('neondb', $config['database']);
        $this->assertSame(['connect_timeout' => '5', 'client_encoding' => 'UTF8', 'sslmode' => 'verify-full', 'channel_binding' => 'require',
            'sslrootcert' => '/etc/ssl/certs/ca-certificates.crt'], $config['libpq']);
    }

    public function test_a_local_url_is_left_as_it_is_and_the_connection_is_set_up_as_next_js_sets_up_its_pool(): void
    {
        $this->assertSame('postgres://typle:x@127.0.0.1:5433/typle', DatabaseUrl::rewrite('postgres://typle:x@127.0.0.1:5433/typle'));
        $config = DatabaseUrl::config('postgres://typle:x@127.0.0.1:5433/typle');
        $this->assertSame(['127.0.0.1', 5433, 'typle', 'typle', 'x'], [$config['host'], $config['port'], $config['database'], $config['username'], $config['password']]);
        $this->assertSame('5', $config['libpq']['connect_timeout']);
        $this->assertSame(1, $config['keepalives']);
        $this->assertSame(['statement_timeout' => 5000], $config['server_options']);
        $this->assertSame([\Pdo\Pgsql::ATTR_DISABLE_PREPARES => true], $config['options']);
    }

    public function test_a_url_without_sslmode_is_checked_too_unless_every_host_it_names_is_local(): void
    {
        $certificate = '/etc/ssl/certs/ca-certificates.crt';
        $rewritten = static function (string $url): array {
            parse_str(explode('#', explode('?', DatabaseUrl::rewrite($url), 2)[1] ?? '')[0], $query);

            return $query;
        };
        $this->assertSame('postgres://u:p@db.example.com:5432/typle?sslmode=verify-full&sslrootcert=%2Fetc%2Fssl%2Fcerts%2Fca-certificates.crt',
            DatabaseUrl::rewrite('postgres://u:p@db.example.com:5432/typle'));
        $this->assertSame('postgres://u:p@db.example.com/typle?sslmode=verify-full&sslrootcert=%2Fetc%2Fssl%2Fcerts%2Fca-certificates.crt#f',
            DatabaseUrl::rewrite('postgres://u:p@db.example.com/typle#f'));
        $this->assertSame(['connect_timeout' => '10', 'sslmode' => 'verify-full', 'sslrootcert' => $certificate], $rewritten('postgres://u:p@db.example.com/typle?connect_timeout=10'));
        $this->assertSame(['sslmode' => 'verify-full', 'sslrootcert' => '/my/root.crt'], $rewritten('postgres://u:p@db.example.com/typle?sslmode=&sslrootcert=/my/root.crt'));
        $config = DatabaseUrl::config('postgres://u:p@db.example.com/typle');
        $this->assertSame(['db.example.com', 'verify-full', $certificate], [$config['host'], $config['libpq']['sslmode'], $config['libpq']['sslrootcert']]);

        // Not this machine: a name or address elsewhere, also when only one of several hosts, or only a parameter, names it.
        foreach ([
            'postgres://u:p@host.docker.internal:5433/typle', 'postgres://u:p@10.0.0.5/typle', 'postgres://u:p@128.0.0.1/typle',
            'postgres://u:p@[2001:db8::1]:5432/typle', 'postgres://u:p@localhost.example.com/typle', 'postgres://u:p@localhost:5432,db.example.com:5432/typle',
            'postgres://u:p@localhost/typle?host=db.example.com', 'postgres:///typle?host=/var/run/postgresql,db.example.com', 'postgres://u:p@localhost/typle?hostaddr=10.0.0.5',
            'postgres://u:p%40localhost@db.example.com/typle',
        ] as $url) {
            $this->assertSame('verify-full', $rewritten($url)['sslmode'] ?? null, $url);
            $this->assertSame($certificate, $rewritten($url)['sslrootcert'] ?? null, $url);
        }

        // This machine: left as written (libpq's prefer, as before).
        foreach ([
            'postgres://typle:x@127.0.0.1:5433/typle', 'postgres://typle:x@localhost/typle', 'postgres://typle:x@LOCALHOST:5432/typle?connect_timeout=10',
            'postgres://typle:x@127.8.9.10/typle', 'postgres://typle:x@[::1]:5432/typle', 'postgres://typle:x@[0:0:0:0:0:0:0:1]/typle', 'postgres:///typle',
            'postgres://typle:x@/typle', 'postgres://%2Fvar%2Frun%2Fpostgresql/typle', 'postgres:///typle?host=/var/run/postgresql',
            'postgres://typle:x@localhost:5432,127.0.0.1:5433/typle', 'postgres://typle:x@localhost/typle?hostaddr=127.0.0.1&sslmode=', 'postgres://typle:x@localhost/typle?host=::1',
        ] as $url) {
            $this->assertSame($url, DatabaseUrl::rewrite($url));
        }

        // disable and allow are the writer's choice, wherever the host is; verify-full needs nothing.
        foreach (['postgres://u:p@db.example.com/typle?sslmode=disable', 'postgres://u:p@db.example.com/typle?sslmode=allow', 'postgres://u:p@db.example.com/typle?sslmode=verify-full'] as $url) {
            $this->assertSame($url, DatabaseUrl::rewrite($url));
        }
    }

    public function test_the_url_is_database_url_else_postgres_url_and_typle_test_database_url_in_the_tests(): void
    {
        $this->assertSame('postgres://a', DatabaseUrl::fromEnv(['DATABASE_URL' => 'postgres://a', 'POSTGRES_URL' => 'postgres://b'], 'production'));
        $this->assertSame('postgres://b', DatabaseUrl::fromEnv(['DATABASE_URL' => '', 'POSTGRES_URL' => 'postgres://b'], 'production'));
        $this->assertSame('postgres://t', DatabaseUrl::fromEnv(['DATABASE_URL' => 'postgres://a', 'TYPLE_TEST_DATABASE_URL' => 'postgres://t'], 'testing'));
        $this->assertNull(DatabaseUrl::fromEnv([], 'production'));
    }
}
