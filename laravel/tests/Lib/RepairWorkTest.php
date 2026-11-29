<?php

namespace Tests\Lib;

use App\Typle\AppError;
use App\Typle\FollowedPacks;
use App\Typle\JsonValue;
use App\Typle\Library;
use App\Typle\Limits;
use App\Typle\OfficialPack;
use App\Typle\Value;
use App\Typle\WordPacks;
use App\Typle\WorkspaceChanges;
use Closure;
use stdClass;
use Tests\Support\QuadraticFollowedPacks;
use Tests\Support\QuadraticWordPacks;
use Tests\TestCase;
use Throwable;

/**
 * The repair of a library does the work of its size, not of its square: the lookups that replaced the scans of the
 * earlier lists give what the scans gave (tests/Support/Quadratic*.php keep the old code), and a body made to need
 * millions of renaming retries is refused as one of too many lists before it has spent them.
 */
class RepairWorkTest extends TestCase
{
    private const AT = '2026-09-06T00:00:00.000Z';

    /** Few names, so they collide: in other cases, with spaces around, already numbered, and at the limit of a name. */
    private static function names(): array
    {
        $long = str_repeat('x', Limits::MAX_LIST_NAME);

        return ['a', 'A', ' a ', 'b', 'a（2）', 'A（3）', 'b（2）', '1', '01', $long, strtoupper($long), substr($long, 1).'（2）', substr($long, 2).'（10）'];
    }

    private static function levels(): array
    {
        $long = str_repeat('y', Limits::MAX_LEVEL);

        return ['a', 'A', 'b', 'a（2）', '1', $long, substr($long, 1).'（2）', '・a・', ' '];
    }

    private static function pick(array $items): mixed
    {
        return $items[mt_rand(0, count($items) - 1)];
    }

    private static function chance(int $percent): bool
    {
        return mt_rand(1, 100) <= $percent;
    }

    private static function word(): stdClass
    {
        return Value::object(['display' => 'a', 'input' => 'a', 'annotation' => '']);
    }

    /** A list as decodeLists leaves one, with the fields the repairs read chosen at random. */
    private static function randomList(int $index, array $packIds): stdClass
    {
        $list = Value::object(['id' => "l{$index}", 'name' => self::pick(self::names())]);
        if (self::chance(85)) {
            $list->packId = self::pick($packIds);
        }
        if (self::chance(50)) {
            $list->levels = array_map(static fn () => self::pick(self::levels()), array_fill(0, mt_rand(0, 3), null));
        }
        if (self::chance(20)) {
            $list->category = self::pick(['', ' c ', 'd']);
        }
        if (self::chance(20)) {
            $list->tags = array_map(static fn () => self::pick(['t', 'T', ' t ', 'u', '']), array_fill(0, mt_rand(0, 3), null));
        }
        if (self::chance(40)) {
            $list->group = self::pick(['', 'g', ' g ', 'G', 'h', 'a']);
        }
        $list->words = [self::word()];
        $list->records = [];
        $list->createdAt = '2026-09-0'.mt_rand(1, 9).'T00:00:00.000Z';

        return $list;
    }

    private static function randomLibrary(): Library
    {
        $packs = [];
        $packIds = ['p0', 'p1', 'p2', '1', 'gone', 'pack-l0', 'pack-l3'];
        foreach (array_slice($packIds, 0, mt_rand(0, 4)) as $id) {
            $pack = Value::object(['id' => $id, 'name' => self::pick(self::names()), 'createdAt' => self::AT]);
            if (self::chance(20)) {
                $pack->category = 'c';
            }
            $packs[] = $pack;
        }
        $lists = [];
        foreach (range(0, mt_rand(0, 60)) as $index) {
            $lists[] = self::randomList($index, $packIds);
        }

        return new Library($packs, $lists);
    }

    private static function copy(Library $library): Library
    {
        return new Library(Value::deepCopy($library->packs), Value::deepCopy($library->lists));
    }

    /** The library as JSON (the order of lists, packs and keys counts), or the error the call ended in. */
    private static function outcome(Closure $call): string
    {
        try {
            $library = $call();
        } catch (Throwable $error) {
            return $error::class.': '.$error->getMessage();
        }

        return $library === null ? 'ok' : JsonValue::generate(['packs' => $library->packs, 'lists' => $library->lists]);
    }

    public function test_a_repair_gives_what_the_scans_of_the_earlier_lists_gave(): void
    {
        mt_srand(20261129);
        $renamed = 0;
        for ($round = 0; $round < 400; $round++) {
            $library = self::randomLibrary();
            $before = self::outcome(static fn () => self::copy($library));
            $old = self::outcome(static fn () => QuadraticWordPacks::repairLibrary(self::copy($library)));
            $new = self::outcome(static fn () => WordPacks::repairLibrary(self::copy($library)));
            $this->assertSame($old, $new, "round {$round}");
            $this->assertStringStartsWith('{', $new, "round {$round}");
            $renamed += $new === $before ? 0 : 1;
        }
        $this->assertGreaterThan(300, $renamed);
    }

    public function test_lists_with_groups_are_made_packs_as_the_scan_of_each_groups_lists_made_them(): void
    {
        mt_srand(20261130);
        for ($round = 0; $round < 300; $round++) {
            $lists = self::randomLibrary()->lists;
            $old = self::outcome(static fn () => QuadraticWordPacks::convertLibrary(Value::deepCopy($lists)));
            $new = self::outcome(static fn () => WordPacks::convertLibrary(Value::deepCopy($lists)));
            $this->assertSame($old, $new, "round {$round}");
            $this->assertStringStartsWith('{', $new, "round {$round}");
        }
    }

    public function test_a_library_is_checked_as_the_scans_of_the_earlier_paths_checked_it(): void
    {
        mt_srand(20261201);
        $outcomes = [];
        for ($round = 0; $round < 600; $round++) {
            $library = self::randomLibrary();
            // Mostly libraries a repair has put in order (so the checks of the levels are reached), their levels then
            // changed at random.
            if (self::chance(80)) {
                $library = WordPacks::repairLibrary($library);
                foreach ($library->lists as $index => $list) {
                    if (self::chance(15)) {
                        $library->lists[$index] = Value::merge($list, ['levels' => [self::pick(self::levels())]]);
                    } elseif (self::chance(3)) {
                        $library->lists[$index] = Value::merge($list, ['levels' => ['a', 'b']]);
                    }
                }
            }
            $old = self::outcome(static function () use ($library) {
                QuadraticWordPacks::validateLibrary(self::copy($library));
            });
            $new = self::outcome(static function () use ($library) {
                WordPacks::validateLibrary(self::copy($library));
            });
            $this->assertSame($old, $new, "round {$round}");
            $outcomes[$new] = true;
        }
        $this->assertEqualsCanonicalizing(['ok', AppError::class.': levelsConflict', AppError::class.': tooManyLevels', 'App\Typle\PlainError: Invalid packs'], array_keys($outcomes));
    }

    public function test_paths_of_several_levels_overlap_as_the_pairwise_comparison_found(): void
    {
        $overlap = Closure::bind(static fn (array $a, array $b): bool => QuadraticWordPacks::pathsOverlap($a, $b), null, QuadraticWordPacks::class);
        mt_srand(20261202);
        $refused = 0;
        for ($round = 0; $round < 500; $round++) {
            $accepted = [];
            $paths = [];
            $starts = [];
            for ($index = 0; $index < 40; $index++) {
                // Levels that would run together if a path were only joined: "1", "11", "1:1", "", and numbers as PHP's keys.
                $path = array_map(static fn () => self::pick(['a', 'b', '1', '11', '1:1', '', '0', '01']), array_fill(0, mt_rand(1, 4), null));
                $old = ! Value::any($accepted, static fn (array $other) => $overlap($other, $path));
                $this->assertSame($old, WordPacks::claimPath($paths, $starts, $path), "round {$round}: ".JsonValue::generate($path));
                if ($old) {
                    $accepted[] = $path;
                } else {
                    $refused++;
                }
            }
        }
        $this->assertGreaterThan(1000, $refused);
    }

    public function test_followed_packs_are_made_equal_to_the_official_ones_as_the_scan_of_each_packs_lists_made_them(): void
    {
        mt_srand(20261203);
        $official = [];
        foreach (['o0', 'o1', 'o2'] as $number => $catalogId) {
            $lists = [];
            foreach (range(0, $number + 1) as $index) {
                $list = Value::object(['id' => "official-{$index}", 'name' => "Official {$index}", 'packId' => $catalogId, 'words' => [self::word()], 'records' => [], 'createdAt' => self::AT]);
                if ($index === 1) {
                    $list->levels = ['L'];
                }
                $lists[] = $list;
            }
            $pack = Value::object(['id' => $catalogId, 'name' => "Pack {$catalogId}", 'category' => 'c', 'createdAt' => self::AT,
                'origin' => Value::object(['catalogId' => $catalogId, 'version' => 1])]);
            $official[] = new OfficialPack($catalogId, 1, $pack, $lists);
        }
        for ($round = 0; $round < 300; $round++) {
            $packs = [];
            foreach (['p0', 'p1', 'p2', 'o1', '1'] as $id) {
                if (self::chance(25)) {
                    continue;
                }
                $pack = Value::object(['id' => $id, 'name' => "Mine {$id}", 'createdAt' => self::AT]);
                if (self::chance(70)) {
                    $pack->origin = Value::object(['catalogId' => self::pick(['o0', 'o1', 'o2', 'gone']), 'version' => 1]);
                    if (self::chance(80)) {
                        $pack->origin->followed = true;
                    }
                }
                $packs[] = $pack;
            }
            $lists = [];
            foreach (range(0, mt_rand(0, 25)) as $index) {
                $list = Value::object(['id' => "l{$index}", 'name' => "List {$index}", 'packId' => self::pick(['p0', 'p1', 'p2', 'o1', '1', 'gone']),
                    'words' => [self::word()], 'records' => [], 'createdAt' => self::AT]);
                if (self::chance(70)) {
                    $list->origin = Value::object(['listId' => self::pick(['official-0', 'official-1', 'official-2', 'official-9', '1'])]);
                }
                if (self::chance(20)) {
                    $list->writing = Value::object(['language' => 'en']);
                }
                $lists[] = $list;
            }
            $library = new Library($packs, $lists);
            $old = self::outcome(static fn () => QuadraticFollowedPacks::followOfficial(self::copy($library), $official));
            $new = self::outcome(static fn () => FollowedPacks::followOfficial(self::copy($library), $official));
            $this->assertSame($old, $new, "round {$round}");
            $this->assertStringStartsWith('{', $new, "round {$round}");
        }
    }

    /** A list in as few bytes as a save takes one in, so that ten thousand fit in a body of 1 MiB. */
    private static function list(int $index, string $name, array $more = []): string
    {
        return JsonValue::generate(Value::object(['id' => base_convert((string) $index, 10, 36), 'name' => $name, ...$more, 'words' => [], 'records' => [],
            'createdAt' => '1', 'origin' => Value::object(['listId' => 'x'])]));
    }

    /** The change of a PUT body of the lists (and the packs, when given), as /api/workspace reads it. */
    private static function change(array $lists, ?string $packs = null): array
    {
        $fields = JsonValue::parse('{"revision":0,"accountId":"github:1","lists":['.implode(',', $lists).']'.($packs === null ? '' : ',"packs":'.$packs).'}');
        $read = WorkspaceChanges::read($fields);
        self::assertSame('ok', $read[0], $read[1] ?? '');

        return [$read[2], strlen(JsonValue::generate($fields))];
    }

    private function assertRefusedFast(string $key, array $lists, ?string $packs = null): void
    {
        $started = hrtime(true);
        [$change, $size] = self::change($lists, $packs);
        $this->assertLessThan(1 << 20, $size, 'the body fits in a save');
        try {
            WorkspaceChanges::encode($change);
            $this->fail("the change was not refused with {$key}");
        } catch (AppError $error) {
            $this->assertSame($key, $error->key);
        }
        // The scans took minutes for these bodies; the limit leaves seconds even on a slow machine.
        $this->assertLessThan(20.0, (hrtime(true) - $started) / 1e9);
    }

    public function test_ten_thousand_lists_of_one_name_are_refused_as_too_many_lists_before_their_names_are_all_tried(): void
    {
        $this->assertRefusedFast('listLimit', array_map(static fn (int $index) => self::list($index, 'a'), range(1, 10000)));
    }

    public function test_seven_thousand_lists_of_one_level_in_one_pack_are_refused_as_too_many_lists(): void
    {
        // Sent with their pack and two levels each, the lists pass the checks of a save; the repair then joins the levels
        // into one that every list shares.
        $lists = array_map(static fn (int $index) => self::list($index, "n{$index}", ['packId' => 'p', 'levels' => ['a', 'b']]), range(1, 7000));
        $this->assertRefusedFast('listLimit', $lists, '[{"id":"p","name":"P","createdAt":"'.self::AT.'"}]');
    }

    public function test_ten_thousand_lists_of_different_names_are_checked_and_repaired_in_the_time_of_their_number(): void
    {
        $started = hrtime(true);
        $lists = array_map(static fn (int $index) => self::list($index, "n{$index}", ['packId' => 'p']), range(1, 10000));
        [$change] = self::change($lists, '[{"id":"p","name":"P","createdAt":"'.self::AT.'"}]');
        // Nothing is renamed, so no retry is counted: the limit of lists refuses the save afterwards (WorkspaceStore).
        $this->assertSame(10000, WorkspaceChanges::encode($change)->library->own);
        $this->assertLessThan(20.0, (hrtime(true) - $started) / 1e9);
    }

    public function test_the_retries_of_one_repair_are_counted_up_to_the_limit(): void
    {
        // The n-th list of a name takes n - 1 retries: 707 lists of one name take 249,571, 708 take 250,278.
        $library = static fn (int $count) => new Library([], array_map(static fn (int $index) => JsonValue::parse(self::list($index, 'a')), range(1, $count)));
        $this->assertLessThanOrEqual(WordPacks::MAX_RETRIES, 707 * 706 / 2);
        $this->assertGreaterThan(WordPacks::MAX_RETRIES, 708 * 707 / 2);
        $this->assertSame(
            self::outcome(static fn () => QuadraticWordPacks::repairLibrary($library(707))),
            self::outcome(static fn () => WordPacks::repairLibrary($library(707))),
        );
        $this->assertSame(AppError::class.': listLimit', self::outcome(static fn () => WordPacks::repairLibrary($library(708))));
        // Each repair counts its own retries: one that follows another starts from none.
        $this->assertStringStartsWith('{', self::outcome(static fn () => WordPacks::repairLibrary($library(707))));
    }

    public function test_more_followed_packs_than_can_be_copied_are_refused_before_the_catalog_is_copied(): void
    {
        $first = \App\Typle\Catalog::official()[0];
        $packs = static fn (int $count) => array_map(static fn (int $index) => Value::object(['id' => "f{$index}", 'name' => "F{$index}", 'createdAt' => self::AT,
            'origin' => Value::object(['catalogId' => $first->catalogId, 'version' => 1, 'followed' => true])]), range(1, $count));
        $kept = \App\Typle\Catalog::followed(new Library($packs(FollowedPacks::MAX_SYNCED_PACKS), []));
        $this->assertCount(FollowedPacks::MAX_SYNCED_PACKS, $kept->packs);
        try {
            \App\Typle\Catalog::followed(new Library($packs(FollowedPacks::MAX_SYNCED_PACKS + 1), []));
            $this->fail('the library was not refused');
        } catch (AppError $error) {
            $this->assertSame('followLimit', $error->key);
        }
    }
}
