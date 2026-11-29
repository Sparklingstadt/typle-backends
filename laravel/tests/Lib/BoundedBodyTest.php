<?php

namespace Tests\Lib;

use App\Http\BoundedBody;
use App\Http\Controllers\Controller;
use Illuminate\Http\Request;
use Symfony\Component\HttpFoundation\Request as SymfonyRequest;
use Tests\TestCase;

/**
 * No more of a body is read, and so decoded by Laravel while it makes the request, than one byte past what a save may
 * have (App\Http\BoundedBody).
 */
class BoundedBodyTest extends TestCase
{
    private function fileOf(string $content): string
    {
        $path = tempnam(sys_get_temp_dir(), 'body');
        file_put_contents($path, $content);

        return $path;
    }

    public function test_a_body_is_read_up_to_one_byte_past_the_limit_of_a_save(): void
    {
        $this->assertSame(Controller::MAX_BODY_BYTES + 1, BoundedBody::MAX_BYTES);
        $long = '['.str_repeat('0,', 16 << 20).'0]';
        $path = $this->fileOf($long);
        try {
            $before = memory_get_peak_usage();
            $read = BoundedBody::read($path);
            $this->assertSame(substr($long, 0, BoundedBody::MAX_BYTES), $read);
            // The rest of the 32 MiB is not read into memory.
            $this->assertLessThan(4 << 20, memory_get_peak_usage() - $before);
        } finally {
            unlink($path);
        }
    }

    public function test_a_body_within_the_limit_is_read_whole(): void
    {
        foreach (['', '{"a":1}', str_repeat('a', Controller::MAX_BODY_BYTES), str_repeat('a', Controller::MAX_BODY_BYTES + 1)] as $body) {
            $path = $this->fileOf($body);
            try {
                $this->assertSame($body, BoundedBody::read($path));
            } finally {
                unlink($path);
            }
        }
    }

    public function test_the_requests_symfony_makes_hold_the_bounded_body_and_a_body_given_is_kept(): void
    {
        // bootstrap/app.php installed the factory: Symfony makes Illuminate requests through it.
        $made = SymfonyRequest::create('/api/workspace', 'PUT', server: ['CONTENT_TYPE' => 'application/json']);
        $this->assertInstanceOf(Request::class, $made);
        // Nothing was given, so php://input was read (empty here), not left to be read whole later.
        $this->assertSame('', (fn () => $this->content)->call($made));

        $given = BoundedBody::request(server: ['CONTENT_TYPE' => 'application/json', 'REQUEST_METHOD' => 'PUT'], content: '{"a":[1,2]}');
        $this->assertSame('{"a":[1,2]}', $given->getContent());
        $this->assertSame(['a' => [1, 2]], Request::createFromBase($given)->json()->all());
        $this->assertInstanceOf(Request::class, Request::create('/api/health'));
    }

    public function test_what_laravel_decodes_of_a_long_json_body_is_what_was_read_of_it(): void
    {
        $path = $this->fileOf('['.str_repeat('0,', 16 << 20).'0]');
        try {
            $read = BoundedBody::read($path);
        } finally {
            unlink($path);
        }
        $before = memory_get_peak_usage();
        $request = Request::createFromBase(BoundedBody::request(server: ['CONTENT_TYPE' => 'application/json', 'REQUEST_METHOD' => 'PUT'], content: $read));
        // Cut short, the body is no JSON: nothing of it is kept, and decoding it took a fraction of a worker's memory.
        $this->assertSame([], $request->json()->all());
        $this->assertSame(BoundedBody::MAX_BYTES, strlen($request->getContent()));
        $this->assertLessThan(64 << 20, memory_get_peak_usage() - $before);
    }
}
