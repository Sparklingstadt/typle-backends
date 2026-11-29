<?php

declare(strict_types=1);

namespace App\Typle;

use stdClass;

/**
 * src/lib/wordPacks.ts, src/lib/workspaceDocument.ts (unique, fit) and the counts of src/lib/listOverview.ts.
 */
final class WordPacks
{
    private const EDGE = '/\A(?:'.Js::SPACE.'|・)+|(?:'.Js::SPACE.'|・)+\z/u';

    private const LABELS = ['group', 'category', 'tags'];

    /**
     * The renaming retries one repair of a library may spend. Renaming the n-th of n equal names takes n retries, so
     * the lists a save may hold (Limits::MAX_LISTS, and the official lists of the followed packs) need some tens of
     * thousands at most; a body of thousands of equal names would need tens of millions before the limits are checked.
     */
    public const MAX_RETRIES = 250_000;

    public static function nameKey(string $name): string
    {
        return Js::lower(Js::trim($name));
    }

    /**
     * Counts one renaming retry of a repair (retries is the repair's own counter: nothing is kept between requests),
     * and refuses the library as one of too many lists once the repair has spent MAX_RETRIES.
     */
    private static function retry(int &$retries): void
    {
        if (++$retries > self::MAX_RETRIES) {
            throw new AppError('listLimit');
        }
    }

    /**
     * unique of workspaceDocument.ts: wanted, or its first variant whose lowercase is not taken yet.
     *
     * @param  array<string, true>  $taken
     * @param  int  $retries  the counter of the repair this is part of (retry)
     */
    public static function unique(array &$taken, string $wanted, callable $variant, int &$retries): string
    {
        $value = $wanted;
        $count = 2;
        while (isset($taken[Js::lower($value)])) {
            self::retry($retries);
            $value = $variant($count);
            $count++;
        }
        $taken[Js::lower($value)] = true;

        return $value;
    }

    /** fit of workspaceDocument.ts: name cut to leave room for suffix, without splitting a surrogate pair. */
    public static function fit(string $name, string $suffix, int $limit = Limits::MAX_NAME): string
    {
        return Js::trimEnd(Js::sliceTo($name, $limit - Js::length($suffix))).$suffix;
    }

    private static function numbered(string $name): callable
    {
        return static fn (int $count): string => self::fit($name, "（{$count}）");
    }

    private static function levelPath(stdClass $list): array
    {
        $levels = Value::prop($list, 'levels');

        return is_array($levels) && $levels !== [] ? $levels : [$list->name];
    }

    /**
     * A path as a key of a PHP array: each level after its length in bytes, so no two paths share a key, and no key is
     * a number PHP would turn into an int.
     */
    private static function pathKey(array $path): string
    {
        $key = '';
        foreach ($path as $level) {
            $key .= strlen($level).':'.$level;
        }

        return $key;
    }

    private static function bare(string $level): string
    {
        return preg_replace(self::EDGE, '', $level);
    }

    private static function joinLevels(array $levels): ?string
    {
        $parts = array_values(array_filter(array_map(self::bare(...), $levels), static fn (string $level) => $level !== ''));
        $joined = self::bare(self::fit(implode('・', $parts), '', Limits::MAX_LEVEL));

        return $joined === '' ? null : $joined;
    }

    private static function collapseLevels(stdClass $list): stdClass
    {
        $levels = Value::prop($list, 'levels');
        if (! is_array($levels) || count($levels) <= 1) {
            return $list;
        }
        $joined = self::joinLevels($levels);

        return $joined !== null ? Value::merge($list, ['levels' => [$joined]]) : Value::except($list, 'levels');
    }

    /**
     * Two paths overlap when one starts with the other. Here every path has one level (collapseLevels leaves at most
     * one, and a list without levels stands under its name), so a path overlaps an accepted one only when they are
     * equal: the accepted paths of a pack are a set, not a list to scan for every list.
     */
    private static function separateLevels(Library $library, int &$retries): Library
    {
        $lists = array_map(self::collapseLevels(...), $library->lists);
        $names = [];
        foreach ($lists as $list) {
            $names[$list->packId][self::nameKey($list->name)] = true;
        }
        $accepted = [];
        $separated = [];
        foreach ($lists as $list) {
            $packId = $list->packId;
            $levels = Value::prop($list, 'levels');
            $hasLevels = is_array($levels) && $levels !== [];
            $base = self::levelPath($list);
            $path = $base;
            $ownName = self::nameKey($list->name);
            $count = 2;
            while (true) {
                $taken = isset($accepted[$packId][self::pathKey($path)]);
                if (! $taken && ! $hasLevels) {
                    // A list renamed here must not take the name of another list of its pack either.
                    $name = self::nameKey($path[0]);
                    $taken = $name !== $ownName && isset($names[$packId][$name]);
                }
                if (! $taken) {
                    break;
                }
                self::retry($retries);
                $path[0] = self::fit($base[0], "（{$count}）", $hasLevels ? Limits::MAX_LEVEL : Limits::MAX_LIST_NAME);
                $count++;
            }
            $accepted[$packId][self::pathKey($path)] = true;
            if ($path[0] === $base[0]) {
                $separated[] = $list;
            } elseif ($hasLevels) {
                $separated[] = Value::merge($list, ['levels' => $path]);
            } else {
                $names[$packId][self::nameKey($path[0])] = true;
                $separated[] = Value::merge($list, ['name' => $path[0]]);
            }
        }

        return new Library($library->packs, $separated);
    }

    /** A pack with description, tags and origin.followed saved as null left out (withoutNulls). */
    private static function withoutNulls(mixed $pack): mixed
    {
        if (! $pack instanceof stdClass) {
            return $pack;
        }
        $origin = Value::prop($pack, 'origin');
        $cleanOrigin = $origin instanceof stdClass && property_exists($origin, 'followed') && $origin->followed === null
            ? Value::except($origin, 'followed')
            : $origin;
        $result = Value::except($pack, 'description', 'tags', 'origin');
        if (Value::prop($pack, 'description') !== null && property_exists($pack, 'description')) {
            $result->description = $pack->description;
        }
        if (Value::prop($pack, 'tags') !== null && property_exists($pack, 'tags')) {
            $result->tags = $pack->tags;
        }
        if (property_exists($pack, 'origin')) {
            $result->origin = $cleanOrigin;
        }

        return $result;
    }

    /** @return list<stdClass> */
    public static function decodePacks(mixed $value): array
    {
        if (! is_array($value)) {
            throw new AppError('savedDataCorrupted');
        }

        $packs = array_map(self::withoutNulls(...), $value);
        $ids = [];
        foreach ($packs as $pack) {
            if (! Value::truthy($pack) || ! $pack instanceof stdClass || ! is_string(Value::prop($pack, 'id')) || $pack->id === '' || isset($ids[$pack->id]) ||
                ! is_string(Value::prop($pack, 'name')) || ! is_string(Value::prop($pack, 'createdAt')) ||
                (property_exists($pack, 'description') && ! is_string($pack->description)) ||
                (property_exists($pack, 'category') && ! is_string($pack->category)) ||
                (property_exists($pack, 'tags') && (! is_array($pack->tags) || Value::any($pack->tags, static fn ($tag) => ! is_string($tag)))) ||
                (property_exists($pack, 'origin') && self::badOrigin($pack->origin))) {
                throw new AppError('savedDataCorrupted');
            }

            $ids[$pack->id] = true;
        }

        return $packs;
    }

    private static function badOrigin(mixed $origin): bool
    {
        $followed = Value::prop($origin, 'followed');
        $version = Value::prop($origin, 'version');

        return ! Value::truthy($origin) || ! is_string(Value::prop($origin, 'catalogId')) ||
            ! (is_int($version) || is_float($version)) || ($followed !== Undefined::Value && $followed !== true);
    }

    /**
     * normalizeLabels of wordLists.ts: category and tags trimmed, empty and repeated tags dropped, absent when none.
     *
     * @return array<string, mixed>
     */
    private static function normalizeLabels(mixed $category, ?array $tags): array
    {
        $name = is_string($category) ? Js::trim($category) : '';
        $seen = [];
        $kept = [];
        foreach ($tags ?? [] as $tag) {
            $value = Js::trim($tag);
            if ($value === '' || isset($seen[Js::lower($value)])) {
                continue;
            }
            $seen[Js::lower($value)] = true;
            $kept[] = $value;
        }
        $result = [];
        if ($name !== '') {
            $result['category'] = $name;
        }
        if ($kept !== []) {
            $result['tags'] = $kept;
        }

        return $result;
    }

    private static function strings(mixed $value): ?array
    {
        return is_array($value) ? $value : null;
    }

    private static function withoutLabels(stdClass $list): stdClass
    {
        return Value::except($list, ...self::LABELS);
    }

    private static function labelsOf(mixed $category, array $tags): array
    {
        $labels = self::normalizeLabels($category, $tags);
        if (isset($labels['tags'])) {
            $labels['tags'] = array_slice($labels['tags'], 0, Limits::MAX_TAGS);
        }

        return $labels;
    }

    private static function groupOf(stdClass $list): ?string
    {
        $group = Value::prop($list, 'group');

        return is_string($group) ? Js::trim($group) : null;
    }

    /** Makes packs of lists written with groups (convertLibrary), as the official lists are made into packs. */
    public static function convertLibrary(array $lists): Library
    {
        $retries = 0;
        // The lists of each group, in their order, found once (not by a scan of all lists for every group).
        $keys = [];
        $membersOf = [];
        foreach ($lists as $list) {
            $group = self::groupOf($list);
            $key = $group !== null && $group !== '' ? "group:{$group}" : "list:{$list->id}";
            $keys[] = $key;
            if ($group !== null && $group !== '') {
                $membersOf[$key][] = $list;
            }
        }
        $packs = [];
        $packOf = [];
        $names = [];
        $packIds = [];
        foreach ($lists as $i => $list) {
            $key = $keys[$i];
            if (isset($packOf[$key])) {
                $packIds[] = $packOf[$key]->id;

                continue;
            }

            $grouped = isset($membersOf[$key]);
            $members = $membersOf[$key] ?? [$list];
            $oldest = array_reduce(array_slice($members, 1), static fn ($a, $b) => JsDate::parse($b->createdAt) < JsDate::parse($a->createdAt) ? $b : $a, $members[0]);
            $wanted = $grouped ? self::groupOf($list) : Js::trim($list->name);
            $pack = Value::object(['id' => "pack-{$list->id}", 'name' => self::unique($names, $wanted, self::numbered($wanted), $retries)]);
            $tags = [];
            foreach ($members as $member) {
                array_push($tags, ...(self::strings(Value::prop($member, 'tags')) ?? []));
            }
            foreach (self::labelsOf(Value::prop($list, 'category'), $tags) as $label => $item) {
                $pack->{$label} = $item;
            }
            $pack->createdAt = $oldest->createdAt;
            $packOf[$key] = $pack;
            $packs[] = $pack;
            $packIds[] = $pack->id;
        }
        $placed = [];
        foreach ($lists as $i => $list) {
            $placed[] = Value::merge(self::withoutLabels($list), ['packId' => $packIds[$i]]);
        }

        return self::separateLevels(new Library($packs, $placed), $retries);
    }

    /** Keeps the rules of ownership for data an older app saved: every list in one pack, no empty packs, no repeated names. */
    public static function repairLibrary(Library $library): Library
    {
        $retries = 0;
        $packs = array_map(static fn (stdClass $pack) => clone $pack, $library->packs);
        $byId = [];
        foreach ($packs as $pack) {
            $byId[$pack->id] = $pack;
        }
        $placed = [];
        foreach ($library->lists as $list) {
            $packId = Value::prop($list, 'packId');
            if (is_string($packId) && isset($byId[$packId])) {
                $placed[] = $list;

                continue;
            }

            $id = "pack-{$list->id}";
            if (! isset($byId[$id])) {
                $pack = Value::object(['id' => $id, 'name' => Js::trim($list->name), 'createdAt' => $list->createdAt]);
                $byId[$id] = $pack;
                $packs[] = $pack;
            }
            $placed[] = Value::merge($list, ['packId' => $id]);
        }
        // Labels an older app left on a list move to the pack only while the pack has none.
        $lists = [];
        foreach ($placed as $list) {
            $pack = $byId[$list->packId];
            $packTags = Value::prop($pack, 'tags');
            if (! Value::truthy(Value::prop($pack, 'category')) && (! is_array($packTags) || $packTags === [])) {
                foreach (self::normalizeLabels(Value::prop($list, 'category'), self::strings(Value::prop($list, 'tags'))) as $label => $item) {
                    $pack->{$label} = $item;
                }
            }
            $lists[] = self::withoutLabels($list);
        }
        $used = [];
        foreach ($lists as $list) {
            $used[$list->packId] = true;
        }
        $names = [];
        $kept = [];
        foreach ($packs as $pack) {
            if (! isset($used[$pack->id])) {
                continue;
            }
            $name = Js::trim($pack->name);
            $kept[] = Value::merge($pack, ['name' => self::unique($names, $name, self::numbered($name), $retries)]);
        }
        $listNames = [];
        $named = [];
        foreach ($lists as $list) {
            $name = Js::trim($list->name);
            $listNames[$list->packId] ??= [];
            $named[] = Value::merge($list, ['name' => self::unique($listNames[$list->packId], $name, self::numbered($name), $retries)]);
        }

        return self::separateLevels(new Library($kept, $named), $retries);
    }

    public static function normalizeLibrary(array $lists, ?array $packs): Library
    {
        return self::repairLibrary(new Library($packs ?? [], $lists));
    }

    /** Refuses a library that is not in the saved shape (PlainError), or whose levels a save may not have (AppError). */
    public static function validateLibrary(Library $library): void
    {
        $ids = [];
        $names = [];
        foreach ($library->packs as $pack) {
            $name = self::nameKey($pack->name);
            $id = $pack->id;
            $tags = self::strings(Value::prop($pack, 'tags'));
            $description = Value::prop($pack, 'description');
            $category = Value::prop($pack, 'category');
            if ($id === '' || isset($ids[$id]) || $name === '' || Js::length($pack->name) > Limits::MAX_PACK_NAME || isset($names[$name]) ||
                Js::length(is_string($description) ? $description : '') > Limits::MAX_PACK_DESCRIPTION ||
                Js::length(is_string($category) ? $category : '') > Limits::MAX_CATEGORY ||
                count($tags ?? []) > Limits::MAX_TAGS || Value::any($tags ?? [], static fn ($tag) => Js::length($tag) > Limits::MAX_TAG)) {
                throw new PlainError('Invalid packs');
            }

            $ids[$id] = true;
            $names[$name] = true;
        }
        $listNames = [];
        foreach ($library->lists as $list) {
            $packId = Value::prop($list, 'packId');
            $packKey = is_string($packId) ? $packId : '';
            $listNames[$packKey] ??= [];
            $name = self::nameKey($list->name);
            if (! is_string($packId) || $packId === '' || ! isset($ids[$packId]) || isset($listNames[$packKey][$name]) ||
                Value::any(self::LABELS, static fn (string $key) => property_exists($list, $key))) {
                throw new PlainError('Invalid packs');
            }

            $listNames[$packKey][$name] = true;
        }
        if (count($ids) !== count($listNames)) {
            throw new PlainError('Invalid packs');
        }

        $paths = [];
        $starts = [];
        foreach ($library->lists as $list) {
            $levels = Value::prop($list, 'levels');
            if (is_array($levels) && count($levels) > Limits::MAX_LEVELS) {
                throw new AppError('tooManyLevels');
            }

            $paths[$list->packId] ??= [];
            $starts[$list->packId] ??= [];
            if (! self::claimPath($paths[$list->packId], $starts[$list->packId], self::levelPath($list))) {
                throw new AppError('levelsConflict');
            }
        }
    }

    /**
     * Adds path to the paths of a pack unless it overlaps one of them, and returns whether it was added. Two paths
     * overlap when one starts with the other: a new path does when it is an earlier path, the start of one, or goes on
     * from one. The earlier paths and their proper starts are kept as sets (not scanned for every list).
     *
     * @param  array<string, true>  $paths  the paths added so far, by pathKey
     * @param  array<string, true>  $starts  their proper starts, by pathKey
     * @param  non-empty-list<string>  $path
     */
    public static function claimPath(array &$paths, array &$starts, array $path): bool
    {
        $key = '';
        $own = [];
        foreach ($path as $index => $level) {
            if ($index > 0) {
                if (isset($paths[$key])) {
                    return false;
                }
                $own[] = $key;
            }
            $key .= strlen($level).':'.$level;
        }
        if (isset($paths[$key]) || isset($starts[$key])) {
            return false;
        }
        $paths[$key] = true;
        foreach ($own as $start) {
            $starts[$start] = true;
        }

        return true;
    }

    private static function followedIds(array $packs): array
    {
        $ids = [];
        foreach ($packs as $pack) {
            if (Value::prop(Value::prop($pack, 'origin'), 'followed') === true) {
                $ids[$pack->id] = true;
            }
        }

        return $ids;
    }

    public static function ownListCount(Library $library): int
    {
        $followed = self::followedIds($library->packs);

        return count(array_filter($library->lists, static function ($list) use ($followed): bool {
            $packId = Value::prop($list, 'packId');

            return ! (is_string($packId) && isset($followed[$packId]));
        }));
    }

    public static function followedPackCount(array $packs): int
    {
        return count(self::followedIds($packs));
    }
}
