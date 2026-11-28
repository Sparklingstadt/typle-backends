<?php

declare(strict_types=1);

namespace App\Http;

use App\Http\Controllers\Controller;
use Illuminate\Http\Request;
use Symfony\Component\HttpFoundation\Request as SymfonyRequest;

/**
 * A request's body read only as far as the app looks at it: one byte past the 1 MiB a save may have, which is enough
 * to answer 413 workspaceTooLarge. Laravel decodes the whole body of every JSON request while it makes the request
 * (Request::createFromBase), before the gate or the login is checked, and PHP's post_max_size does not bound
 * php://input, so without this an array of 32 MiB sent by anyone would be decoded into more memory than a worker has.
 * The rest of a longer body is left unread.
 */
final class BoundedBody
{
    public const MAX_BYTES = Controller::MAX_BODY_BYTES + 1;

    /** Makes every request Symfony creates without a body given (createFromGlobals) hold the bounded one. */
    public static function install(): void
    {
        SymfonyRequest::setFactory(self::request(...));
    }

    /**
     * Symfony's request factory. An Illuminate request, so Illuminate\Http\Request::create keeps returning its own
     * class; Request::createFromBase copies either kind.
     *
     * @param  string|resource|null  $content
     */
    public static function request(array $query = [], array $request = [], array $attributes = [], array $cookies = [], array $files = [], array $server = [], $content = null): Request
    {
        return new Request($query, $request, $attributes, $cookies, $files, $server, $content ?? self::read('php://input'));
    }

    /** The first MAX_BYTES bytes of the stream at path. */
    public static function read(string $path): string
    {
        $stream = fopen($path, 'rb');
        try {
            return (string) stream_get_contents($stream, self::MAX_BYTES);
        } finally {
            fclose($stream);
        }
    }
}
