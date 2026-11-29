package typle

import typle.lib.AppError
import typle.lib.FollowedPacks
import typle.lib.JsArray
import typle.lib.JsDate
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.JsonWriter
import typle.lib.LevelPaths
import typle.lib.Library
import typle.lib.OfficialPack
import typle.lib.RepairWork
import typle.lib.WordPacks
import typle.lib.jsArray
import typle.lib.jsObject
import typle.server.DatabaseUrl
import typle.server.Workspace
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Inputs made to cost far more than their size, and the code that bounds that cost held to its earlier answers.

class SecurityTest {
    private fun <T> timed(limitMs: Long, what: String, block: () -> T): T {
        val start = System.nanoTime()
        val result = block()
        val ms = (System.nanoTime() - start) / 1_000_000
        println("$what: $ms ms")
        assertTrue(ms < limitMs, "$what took $ms ms")
        return result
    }

    // The legacy date forms as they were matched before their runs were made possessive (JsDate at 744a9ad).
    private val oldNumeric = Regex(
        "^\\s*(\\d{1,6})[-/](\\d{1,2})[-/](\\d{1,2})(?:[T ]+(\\d{1,2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d+))?)?)?\\s*" +
            "(Z|UTC|GMT|(?:(?:UTC|GMT)?[+-]\\d{2}:?\\d{2}))?\\s*$",
        RegexOption.IGNORE_CASE,
    )
    private val oldWorded = Regex(
        "^\\s*(?:[A-Za-z]+,?\\s+)?(?:(\\d{1,2})\\s+([A-Za-z]+)|([A-Za-z]+)\\s+(\\d{1,2}),?)\\s+(\\d{1,6})" +
            "(?:\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?\\s*((?:UTC|GMT|Z)?(?:[+-]\\d{2}:?\\d{2})?)\\s*(?:\\([^)]*\\))?\\s*$",
        RegexOption.IGNORE_CASE,
    )

    @Test
    fun `the legacy date forms match what they matched before, with the same parts`() {
        val parts = listOf(
            "Sep", "Mon", "sept", "MAY", "x", "7", "07", "12", "2026", "123456", "1", ":", "10:00", "10:00:00", "9:5", ".123", ".", " ", "  ", "\t",
            "\n", ",", "-", "/", "T", "t", "Z", "z", "UTC", "gmt", "+0900", "+09:00", "-0500", "+09", "(JST)", "(", ")", "( a )",
            "2026-09-07", "2026/9/7", "Sep 7", "7 Sep", "Mon,",
        )
        // Dates the forms read, to be changed a little: most stay readable or nearly so.
        val dates = listOf(
            "2026-09-07 10:00:00", "2026/09/07 10:00", "2026-9-7T10:00:00.123 GMT+0900", "2026-09-07 Z", "Mon, 07 Sep 2026 10:00:00 GMT",
            "Mon Sep 07 2026 10:00:00 GMT+0900 (JST)", "Sep 7, 2026", "7 Sep 2026 10:00 UTC", "Sep 7 2026 +09:00 (x)", "Sep 7 2026",
        )
        val random = Random(20261129)
        var matched = 0
        repeat(400_000) { round ->
            val text = if (round % 2 == 0) (1..random.nextInt(1, 12)).joinToString("") { parts[random.nextInt(parts.size)] }
            else {
                val changed = StringBuilder(dates[random.nextInt(dates.size)])
                repeat(random.nextInt(4)) {
                    val at = random.nextInt(changed.length + 1)
                    when (random.nextInt(3)) {
                        0 -> changed.insert(at, parts[random.nextInt(parts.size)])
                        1 -> if (at < changed.length) changed.deleteCharAt(at)
                        else -> changed.insert(at, " ")
                    }
                }
                changed.toString()
            }
            val numeric = oldNumeric.find(text)?.groupValues
            val worded = oldWorded.find(text)?.groupValues
            assertEquals(numeric, JsDate.numeric.find(text)?.groupValues, "numeric: $text")
            assertEquals(worded, JsDate.worded.find(text)?.groupValues, "worded: $text")
            if (numeric != null || worded != null) matched++
        }
        // The comparison is of matches, not only of refusals.
        assertTrue(matched > 20_000, "$matched texts matched")
    }

    @Test
    fun `the forms other than ISO are still read`() {
        for ((text, iso) in listOf(
            "2026-09-07 10:00:00" to "2026-09-07T10:00:00.000Z",
            "2026/09/07 10:00" to "2026-09-07T10:00:00.000Z",
            "2026/09/07" to "2026-09-07T00:00:00.000Z",
            "  2026-9-7T10:00:00.5 GMT+0900  " to "2026-09-07T01:00:00.500Z",
            "Mon, 07 Sep 2026 10:00:00 GMT" to "2026-09-07T10:00:00.000Z",
            "Mon Sep 07 2026 10:00:00 GMT+0900 (JST)" to "2026-09-07T01:00:00.000Z",
            "Sep 7, 2026" to "2026-09-07T00:00:00.000Z",
            "7 September 2026 10:00 utc" to "2026-09-07T10:00:00.000Z",
            "Sep 7 2026" + " ".repeat(JsDate.MAX_LEGACY_LENGTH - 10) to "2026-09-07T00:00:00.000Z",
        )) {
            assertEquals(iso, JsDate.toIsoString(JsDate.parse(text)), text)
        }
        // Past the length the legacy forms are read in, a text that is not ISO is no date; ISO is read at any length.
        assertTrue(JsDate.parse("Sep 7 2026" + " ".repeat(JsDate.MAX_LEGACY_LENGTH - 9)).isNaN())
        assertTrue(JsDate.parse("2026-09-07 10:00:00" + " ".repeat(JsDate.MAX_LEGACY_LENGTH)).isNaN())
        assertEquals("2026-09-07T10:00:00.123Z", JsDate.toIsoString(JsDate.parse("2026-09-07T10:00:00.123" + "4".repeat(500) + "Z")))
    }

    /** Texts that made the old forms try every split of a run between their parts. */
    private fun slowDates(length: Int): List<String> {
        val fill = { head: String, unit: String, tail: String -> head + unit.repeat((length - head.length - tail.length) / unit.length) + tail }
        return listOf(
            fill("2026-09-07", " ", "x"), fill("2026-09-07", "T ", "x"), fill("2026-09-07 10:00:00.", "1", "x"),
            fill("2026-09-07T10:00:00.", "1", "x"),
            fill("Sep 7 2026", " ", "x"), fill("Sep 7 2026", "\t ", "("), fill("Sep 7 2026 (", "(", ""), fill("", " ", "Sep"),
            fill("Mon", " ", "Sep 7 2026 x"), fill("7", " ", "Sep 2026 x"), fill("Sep", " ", "7"), fill("Sep 7,", " ", "2026 10:00 +0900 ("),
        )
    }

    @Test
    fun `a date made to be slow to refuse is refused at once`() {
        // Under the cap, where the forms are tried, and over it, where they are not (2,000 spaces took seconds before).
        for (length in listOf(100, JsDate.MAX_LEGACY_LENGTH, JsDate.MAX_LEGACY_LENGTH + 1, 2_000, 1_000_000)) {
            timed(1_000, "refusing dates of $length") {
                for (text in slowDates(length)) assertTrue(JsDate.parse(text).isNaN(), "${text.take(30)}… ($length)")
            }
        }
        // The forms themselves are linear, whatever the cap: these lengths took hours when the work grew with the cube.
        timed(2_000, "matching the forms against long texts") {
            for (text in slowDates(50_000)) {
                assertEquals(null, JsDate.numeric.find(text), text.take(30))
                assertEquals(null, JsDate.worded.find(text), text.take(30))
            }
        }
    }

    // --- Libraries: the linear repair against the earlier one (Reference.kt) ---

    private val at = "2026-09-07T00:00:00.000Z"
    private val word = jsObject("display" to "a", "input" to "a", "annotation" to "")

    /** Names that collide: a small alphabet in both cases, white space to trim, and names at the limit, where fit cuts. */
    private fun name(random: Random): String = when (random.nextInt(10)) {
        0 -> "x".repeat(200)
        1 -> "X".repeat(199) + "x"
        2 -> "x".repeat(197) + "😀" + "y"
        3 -> " " + "ab".repeat(99) + " "
        4 -> "a（2）"
        else -> (1..random.nextInt(1, 3)).joinToString("") { "aAbB "[random.nextInt(5)].toString() }.ifBlank { "a" }
    }

    private fun level(random: Random): String = when (random.nextInt(8)) {
        0 -> "L".repeat(50)
        1 -> "l".repeat(48) + "😀"
        2 -> "・a ・"
        3 -> ""
        4 -> "a（2）"
        else -> "aAb"[random.nextInt(3)].toString()
    }

    private fun levels(random: Random): JsArray? = when (random.nextInt(6)) {
        0, 1 -> null
        2 -> JsArray()
        3, 4 -> jsArray(listOf(level(random)))
        else -> jsArray((1..random.nextInt(2, 5)).map { level(random) })
    }

    private fun library(random: Random): Library {
        val packs = (0 until random.nextInt(5)).map { i ->
            jsObject("id" to "p$i", "name" to name(random), "createdAt" to at).apply {
                if (random.nextInt(4) == 0) put("category", "c")
                if (random.nextInt(4) == 0) put("tags", jsArray(listOf("t", "T", " u ")))
            }
        }
        val lists = (0 until random.nextInt(60)).map { i ->
            jsObject("id" to "l$i", "name" to name(random), "createdAt" to at, "words" to jsArray(listOf(word)), "records" to JsArray()).apply {
                when (random.nextInt(8)) {
                    0 -> {}
                    1 -> put("packId", "gone")
                    else -> if (packs.isNotEmpty()) put("packId", "p${random.nextInt(packs.size)}")
                }
                levels(random)?.let { put("levels", it) }
                if (random.nextInt(6) == 0) put("category", " c2 ")
                if (random.nextInt(6) == 0) put("tags", jsArray(listOf("v", "V", "w")))
                if (random.nextInt(6) == 0) put("group", "g")
            }
        }
        return Library(packs, lists)
    }

    private fun text(library: Library) = JsonWriter.stringify(mapOf("packs" to library.packs, "lists" to library.lists))

    /** A copy that shares nothing, so neither implementation sees what the other did to its input. */
    private fun copy(library: Library): Library {
        val parsed = JsonParser.parse(text(library)) as JsObject
        return Library(objects(parsed["packs"]), objects(parsed["lists"]))
    }

    /** What block gives, or the error it throws, as text to compare. */
    private fun outcome(block: () -> Any?): String = try {
        when (val result = block()) {
            is Library -> text(result)
            else -> "$result"
        }
    } catch (error: Exception) {
        "${error::class.simpleName}: ${error.message}"
    }

    @Test
    fun `a library is repaired as it was before the scans were made linear`() {
        val random = Random(1)
        var renamed = 0
        repeat(4_000) { round ->
            val library = library(random)
            val before = text(library)
            val expected = outcome { OldWordPacks.repairLibrary(copy(library)) }
            assertEquals(expected, outcome { WordPacks.repairLibrary(copy(library)) }, "repairLibrary, round $round: $before")
            if (expected.count { it == '（' } > before.count { it == '（' }) renamed++
            assertEquals(
                outcome { OldWordPacks.separateLevels(copy(library)) }, outcome { WordPacks.separateLevels(copy(library)) },
                "separateLevels, round $round: $before",
            )
            // A repaired library is valid for both; with levels and packs of the lists changed at random it often is not.
            val repaired = WordPacks.repairLibrary(copy(library))
            assertEquals("kotlin.Unit", outcome { WordPacks.validateLibrary(repaired) }, "round $round")
            val changed = Library(repaired.packs, repaired.lists.map { list ->
                JsObject(list).apply {
                    if (random.nextInt(3) == 0) levels(random).let { if (it == null) remove("levels") else put("levels", it) }
                    if (random.nextInt(10) == 0) put("levels", jsArray(listOf(repaired.lists[random.nextInt(repaired.lists.size)]["name"])))
                    if (random.nextInt(10) == 0) put("packId", repaired.packs[random.nextInt(repaired.packs.size)]["id"])
                }
            })
            assertEquals(
                outcome { OldWordPacks.validateLibrary(changed) }, outcome { WordPacks.validateLibrary(changed) },
                "validateLibrary, round $round: ${text(changed)}",
            )
        }
        assertTrue(renamed > 500, "$renamed libraries had something renamed")
    }

    @Test
    fun `validateLibrary refuses and accepts every kind of library it did`() {
        val random = Random(2)
        val seen = HashMap<String, Int>()
        repeat(4_000) {
            // One or two packs of lists with names of their own, so that the levels decide.
            val packs = (0..random.nextInt(2)).map { jsObject("id" to "p$it", "name" to "P$it", "createdAt" to at) }
            val lists = (0 until random.nextInt(1, 8)).map { i ->
                jsObject("id" to "l$i", "name" to "ab"[random.nextInt(2)] + "$i".take(random.nextInt(2)), "packId" to "p${random.nextInt(packs.size)}").apply {
                    when (random.nextInt(4)) {
                        0 -> {}
                        1 -> put("levels", JsArray())
                        2 -> put("levels", jsArray(listOf(listOf("a", "b", "a0", "b1")[random.nextInt(4)])))
                        else -> if (random.nextInt(8) == 0) put("levels", jsArray(listOf("a", "b")))
                    }
                }
            }
            val library = Library(packs, lists)
            val expected = outcome { OldWordPacks.validateLibrary(library) }
            assertEquals(expected, outcome { WordPacks.validateLibrary(library) }, text(library))
            seen.merge(expected, 1, Int::plus)
        }
        for (kind in listOf("kotlin.Unit", "AppError: levelsConflict", "AppError: tooManyLevels", "PlainError: Invalid packs")) {
            assertTrue((seen[kind] ?: 0) > 100, "$kind: $seen")
        }
    }

    @Test
    fun `paths of several levels overlap the accepted ones as pathsOverlap says`() {
        val random = Random(3)
        // Levels that would run into each other if they were joined without their lengths.
        val parts = listOf("", "a", "b", "1:a", "a1:", ":", "1", "a1:b")
        var overlaps = 0
        repeat(5_000) {
            val accepted = ArrayList<List<String>>()
            val paths = LevelPaths()
            repeat(random.nextInt(1, 12)) {
                val path = (1..random.nextInt(1, 5)).map { parts[random.nextInt(parts.size)] }
                val expected = accepted.any { WordPacks.pathsOverlap(it, path) }
                assertEquals(expected, paths.overlaps(path), "$path against $accepted")
                if (expected) overlaps++
                if (!expected || random.nextBoolean()) {
                    accepted.add(path)
                    paths.add(path)
                }
            }
        }
        assertTrue(overlaps > 1_000, "$overlaps overlaps")
    }

    @Test
    fun `lists with groups are made into packs as before the groups were gathered once`() {
        val random = Random(4)
        repeat(3_000) { round ->
            val lists = (0 until random.nextInt(40)).map { i ->
                jsObject(
                    "id" to "l$i", "name" to name(random), "words" to jsArray(listOf(word)), "records" to JsArray(),
                    // Dates out of order, the same, and unreadable: the pack takes the oldest as the comparison finds it.
                    "createdAt" to listOf("2026-09-07", "2026-09-06", "2025-01-01T00:00:00.000Z", "never", "Sep 7, 2026")[random.nextInt(5)],
                ).apply {
                    if (random.nextInt(3) != 0) put("group", listOf("g", " g ", "G", "", "  ", "x".repeat(200), "h")[random.nextInt(7)])
                    if (random.nextInt(3) == 0) put("category", listOf("c", " d ", "")[random.nextInt(3)])
                    if (random.nextInt(3) == 0) put("tags", jsArray((0..random.nextInt(12)).map { "tT uvw"[random.nextInt(6)].toString() + it % 5 }))
                    levels(random)?.let { put("levels", it) }
                }
            }
            val copyOf = { objects(JsonParser.parse(JsonWriter.stringify(lists))) }
            assertEquals(outcome { OldWordPacks.convertLibrary(copyOf()) }, outcome { WordPacks.convertLibrary(copyOf()) }, "round $round")
        }
    }

    @Test
    fun `followed packs are brought in line as before their lists were gathered once`() {
        val random = Random(5)
        val official = (1..3).map { c ->
            val lists = (1..c + 1).map { i ->
                jsObject("id" to "o$c-$i", "name" to "Official $c $i", "createdAt" to at, "words" to jsArray(listOf(word, word)), "records" to JsArray()).apply {
                    if (i == 2) put("levels", jsArray(listOf("基礎")))
                    if (i == 1) put("writing", jsObject("language" to "ja"))
                }
            }
            OfficialPack("c$c", 1.0, jsObject("id" to "c$c", "name" to "C$c", "description" to "d", "category" to "k", "tags" to jsArray(listOf("t"))), lists)
        }
        repeat(4_000) { round ->
            val packs = (0 until random.nextInt(6)).map { i ->
                // Ids of the user's own, and ones that are the catalog's (copies from before packs were followed).
                jsObject("id" to if (random.nextInt(8) == 0) "c${random.nextInt(1, 4)}-$i".take(2) else "p$i", "name" to "P$i", "createdAt" to at).apply {
                    when (random.nextInt(4)) {
                        0 -> {}
                        1 -> put("origin", jsObject("catalogId" to "c${random.nextInt(1, 5)}", "version" to 1.0))
                        else -> put("origin", jsObject("catalogId" to "c${random.nextInt(1, 5)}", "version" to 1.0, "followed" to true))
                    }
                    if (random.nextBoolean()) put("description", "mine")
                }
            }.distinctBy { it["id"] }
            val lists = (0 until random.nextInt(30)).map { i ->
                jsObject("id" to "l$i", "name" to "n$i", "createdAt" to at, "words" to JsArray(), "records" to jsArray(listOf(jsObject("id" to "r$i")))).apply {
                    put("packId", if (packs.isEmpty() || random.nextInt(8) == 0) "gone" else packs[random.nextInt(packs.size)]["id"])
                    // Followers of an official list, sometimes two of the same one (the first is kept), or of one that is gone.
                    if (random.nextInt(3) != 0) put("origin", jsObject("listId" to "o${random.nextInt(1, 4)}-${random.nextInt(1, 6)}"))
                    if (random.nextInt(5) == 0) put("levels", jsArray(listOf("old")))
                }
            }
            val library = Library(packs, lists)
            assertEquals(
                outcome { OldFollowedPacks.followOfficial(copy(library), official) }, outcome { FollowedPacks.followOfficial(copy(library), official) },
                "round $round: ${text(library)}",
            )
        }
    }

    // --- Libraries made to be slow ---

    private fun change(body: String): Workspace.ChangeOk {
        // What a client could send: a body of 1 MiB at most.
        assertTrue(body.toByteArray().size <= 1 shl 20, "${body.toByteArray().size} bytes")
        return Workspace.readWorkspaceChange(JsonParser.parse(body) as JsObject) as Workspace.ChangeOk
    }

    private fun shortList(i: Int, more: String = "") =
        """{"id":"$i","name":"a","createdAt":"2026","words":[{"display":"a","input":"a","annotation":""}],"records":[]$more}"""

    @Test
    fun `nine thousand lists of one name are refused as too many lists, without the work of naming them apart`() {
        // As many as a body of 1 MiB holds.
        val body = """{"revision":0,"accountId":"github:1","lists":[${(0 until 9_000).joinToString(",") { shortList(it) }}]}"""
        val error = timed(5_000, "refusing 9,000 lists of one name") {
            assertFailsWith<AppError> { Workspace.encodeChange(change(body).change) }
        }
        assertEquals("listLimit", error.key)
    }

    @Test
    fun `seven thousand lists of one level in a pack are refused as too many lists, without the work of telling them apart`() {
        val lists = (0 until 7_000).joinToString(",") { """{"id":"$it","name":"$it","createdAt":"2026","words":[{"display":"a","input":"a","annotation":""}],"records":[],"packId":"p","levels":["a","b"]}""" }
        val body = """{"revision":0,"accountId":"github:1","packs":[{"id":"p","name":"P","createdAt":"2026"}],"lists":[$lists]}"""
        val error = timed(5_000, "refusing 7,000 lists of one level") {
            assertFailsWith<AppError> { Workspace.encodeChange(change(body).change) }
        }
        assertEquals("listLimit", error.key)
    }

    @Test
    fun `lists at the limit that all share a name or a level are still repaired, well within the retries allowed`() {
        // 150 lists, the most a save keeps: about 11,000 retries each for the packs' names and for the levels.
        val named = """{"revision":0,"accountId":"github:1","lists":[${(0 until 150).joinToString(",") { shortList(it) }}]}"""
        val names = Workspace.encodeChange(change(named).change).library!!
        assertEquals(150, names.own)
        assertEquals("a（150）", names.packs.last()["name"])
        val levelled = (0 until 150).joinToString(",") { shortList(it, ""","packId":"p","levels":["a","b"]""").replace("\"name\":\"a\"", "\"name\":\"$it\"") }
        val levels = Workspace.encodeChange(change("""{"revision":0,"accountId":"github:1","packs":[{"id":"p","name":"P","createdAt":"2026"}],"lists":[$levelled]}""").change).library!!
        assertJsonEquals(listOf("a・b（150）"), levels.lists.last()["levels"])
        // The retries allowed, to the last one and past it.
        val work = RepairWork()
        repeat(RepairWork.MAX_RETRIES) { work.retry() }
        assertEquals("listLimit", assertFailsWith<AppError> { work.retry() }.key)
    }

    @Test
    fun `many lists that need no renaming are not held to the retries`() {
        // The repair itself keeps no limit on lists: 9,000 lists with names of their own in one pack pass it as before.
        val lists = (0 until 9_000).map { jsObject("id" to "l$it", "name" to "n$it", "packId" to "p", "createdAt" to at, "words" to jsArray(listOf(word)), "records" to JsArray()) }
        val library = Library(listOf(jsObject("id" to "p", "name" to "P", "createdAt" to at)), lists)
        val repaired = timed(5_000, "repairing 9,000 lists") { WordPacks.repairLibrary(library) }
        assertEquals(text(library), text(repaired))
        timed(5_000, "validating 9,000 lists") { WordPacks.validateLibrary(repaired) }
    }

    @Test
    fun `a library of more followed packs than could be kept is refused before the official lists are copied`() {
        val official = listOf(OfficialPack("c", 1.0, jsObject("id" to "c", "name" to "C"), listOf(jsObject("id" to "o", "name" to "O", "createdAt" to at, "words" to jsArray(listOf(word))))))
        val packs = { count: Int ->
            (0 until count).map { jsObject("id" to "p$it", "name" to "P$it", "createdAt" to at, "origin" to jsObject("catalogId" to "c", "version" to 1.0, "followed" to true)) }
        }
        val most = FollowedPacks.followOfficial(Library(packs(FollowedPacks.MAX_SYNCED_PACKS), emptyList()), official)
        assertEquals(FollowedPacks.MAX_SYNCED_PACKS, most.packs.size)
        val error = assertFailsWith<AppError> { FollowedPacks.followOfficial(Library(packs(FollowedPacks.MAX_SYNCED_PACKS + 1), emptyList()), official) }
        assertEquals("followLimit", error.key)
        // Packs that are not followed do not count.
        val own = (0..FollowedPacks.MAX_SYNCED_PACKS).map { jsObject("id" to "p$it", "name" to "P$it", "createdAt" to at) }
        assertEquals(own.size, FollowedPacks.followOfficial(Library(own, emptyList()), official).packs.size)
    }

    // --- The database URL ---

    private val verified = "sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory"

    @Test
    fun `a database URL without sslmode is verified unless the host is this machine`() {
        for (host in listOf("db.example.com", "10.0.0.5", "host.docker.internal", "128.0.0.1", "127.0.0.1.example.com", "localhost.example.com", "[2001:db8::1]")) {
            assertEquals("jdbc:postgresql://$host/typle?$verified", DatabaseUrl.toJdbc("postgres://typle:x@$host/typle").url, host)
            assertEquals("jdbc:postgresql://$host:5432/typle?$verified", DatabaseUrl.toJdbc("postgres://typle:x@$host:5432/typle?sslmode=").url, host)
            // Said outright, no TLS stays no TLS.
            assertEquals("jdbc:postgresql://$host/typle?sslmode=disable", DatabaseUrl.toJdbc("postgres://typle:x@$host/typle?sslmode=disable").url, host)
        }
        for (host in listOf("localhost", "LOCALHOST", "127.0.0.1", "127.1.2.3", "[::1]")) {
            assertEquals("jdbc:postgresql://$host:5433/typle?sslmode=disable", DatabaseUrl.toJdbc("postgres://typle:x@$host:5433/typle").url, host)
            assertEquals("jdbc:postgresql://$host/typle?sslmode=disable", DatabaseUrl.toJdbc("postgres://typle:x@$host/typle?sslmode=").url, host)
            assertEquals("jdbc:postgresql://$host/typle?$verified", DatabaseUrl.toJdbc("postgres://typle:x@$host/typle?sslmode=require").url, host)
        }
        assertEquals(
            "jdbc:postgresql://db.example.com/typle?sslmode=require&sslfactory=org.postgresql.ssl.NonValidatingFactory",
            DatabaseUrl.toJdbc("postgres://typle:x@db.example.com/typle?sslmode=no-verify").url,
        )
    }

    @Test
    fun `a database URL that cannot be read is refused without repeating it`() {
        val secret = "s3cret-pass"
        for (url in listOf(
            "postgres://typle:$secret @db.example.com/typle", "postgres://typle:$secret^@db.example.com/typle", "postgres://typle:$secret%zz@db.example.com/typle",
            "postgres://typle:$secret@db.example.com:port/typle", "postgres://typle:$secret@/typle", "postgres://typle:$secret@a,b/typle",
            "mysql://typle:$secret@db.example.com/typle", "typle:$secret@db.example.com", "",
        )) {
            val error = assertFailsWith<IllegalArgumentException>(url) { DatabaseUrl.toJdbc(url) }
            var cause: Throwable? = error
            while (cause != null) {
                // As the log writes it ("$error"), and every cause a stack trace would print.
                assertFalse(secret in "$cause", "$url: $cause")
                assertFalse("db.example.com" in "$cause", "$url: $cause")
                cause = cause.cause
            }
        }
    }
}
