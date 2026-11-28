package typle.lib

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// src/server/demoWorkspace.ts and src/lib/sampleLists.ts: the sample the shared demo account starts from and is put back
// to every day: the two sample lists with a week of practice, placed in this week and the one before in Japan, two
// followed official packs and interests already chosen (so the welcome tour is done). DemoTest checks it against what
// typle-r makes (server/internal/workspace/testdata/demo-workspace.json, from scripts/make-demo-fixture.cjs).

object DemoWorkspace {
    /** DEMO_FOLLOWED: the official packs the demo follows, one of programming, one of languages. */
    val followed = listOf("pack-0b27f311-38aa-40aa-9c29-ea17e374e1fe", "pack-english-basic-words")

    private const val MINUTE = 60 * 1000L
    private const val DAY = 24 * 60 * MINUTE

    /** Japan's offset from UTC: the cron resets at 4:00 there, and the dashboard's week starts on Monday at 0:00. */
    private const val JAPAN = 9 * 60 * MINUTE

    private val SAMPLE_DEVICE = jsObject("id" to "demo-device", "name" to "MacBook", "layout" to "US")

    /** Monday 0:00 in Japan of the week of now, in milliseconds since the epoch (weekStart of demoWorkspace.ts). */
    internal fun weekStart(now: Instant): Long {
        val japan = now.toEpochMilli() + JAPAN
        val midnight = japan - Math.floorMod(japan, DAY)
        // 1970-01-01 was a Thursday: day 0 has getUTCDay() 4, and (4 + 6) % 7 days have passed since Monday.
        val days = Math.floorMod(Math.floorDiv(midnight, DAY) + 3, 7L)
        return midnight - days * DAY - JAPAN
    }

    private fun word(input: String, annotation: String) = jsObject("input" to input, "display" to input, "annotation" to annotation)

    /** `run` of sampleLists.ts: a run of the list at the time at (ms), that went wrong once on each of missed. */
    private fun run(id: String, at: Double, time: Double, accuracy: Double, wordCount: Int, vararg missed: String): JsObject {
        val record = jsObject(
            "id" to id, "time" to time, "accuracy" to accuracy, "mistakes" to missed.size.toDouble(), "wordCount" to wordCount.toDouble(),
            "date" to isoDate(at), "device" to SAMPLE_DEVICE.copy(),
        )
        if (missed.isNotEmpty()) record["missed"] = jsArray(missed.map { jsObject("word" to it, "count" to 1.0) })
        return record
    }

    /**
     * sampleLists of src/lib/sampleLists.ts: the sample lists at now, in the week that starts at weekStart (a time no later
     * than now): eight runs spread evenly between its start and now, and three in the week before.
     */
    private fun sampleLists(now: Instant, weekStart: Long): List<JsObject> {
        val start = weekStart.toDouble()
        val current = now.toEpochMilli().toDouble()
        fun thisWeek(slot: Double) = start + (current - start) * slot / 9
        fun lastWeek(daysBefore: Double) = start - daysBefore * DAY + 21 * 60 * MINUTE
        val created = isoDate(start - 7 * DAY)
        return listOf(
            jsObject(
                "id" to "demo-git", "name" to "よく使う Git コマンド", "group" to "Git", "category" to "プログラミング", "tags" to jsArray(listOf("Git")),
                "createdAt" to created,
                "words" to jsArray(listOf(
                    word("git status", "作業ツリーの状態を見る"), word("git add -p", "変更を少しずつステージする"),
                    word("git commit --amend", "直前のコミットを直す"), word("git switch -c", "新しいブランチを作って移る"),
                    word("git log --oneline", "履歴を1行ずつ見る"), word("git rebase -i", "コミットを並べ替える・まとめる"),
                    word("git stash", "変更を一時的に退避する"),
                )),
                "records" to jsArray(listOf(
                    run("demo-git-1", lastWeek(3.0), 42.8, 91.4, 7, "git rebase -i", "git commit --amend"),
                    run("demo-git-2", lastWeek(1.0), 38.1, 94.2, 7, "git rebase -i"),
                    run("demo-git-3", thisWeek(1.0), 33.5, 97.1, 7, "git add -p"),
                    run("demo-git-4", thisWeek(3.0), 31.9, 97.6, 7, "git rebase -i"),
                    run("demo-git-5", thisWeek(5.0), 29.4, 100.0, 7),
                    run("demo-git-6", thisWeek(7.0), 27.6, 100.0, 7),
                )),
            ),
            jsObject(
                "id" to "demo-words", "name" to "ITの英単語", "group" to "英単語", "category" to "語学", "tags" to jsArray(listOf("英語")),
                "createdAt" to created,
                "words" to jsArray(listOf(
                    word("deploy", "配置する・公開する"), word("deprecate", "非推奨にする"), word("idempotent", "何度実行しても同じ結果になる"),
                    word("latency", "遅延"), word("throughput", "処理量"), word("fallback", "代わりの手段"),
                )),
                "records" to jsArray(listOf(
                    run("demo-words-1", lastWeek(2.0), 35.2, 88.9, 6, "idempotent", "throughput"),
                    run("demo-words-2", thisWeek(2.0), 30.7, 93.8, 6, "idempotent"),
                    run("demo-words-3", thisWeek(4.0), 28.3, 95.5, 6, "deprecate"),
                    run("demo-words-4", thisWeek(6.0), 26.1, 97.0, 6, "idempotent"),
                    run("demo-words-5", thisWeek(8.0), 24.8, 100.0, 6),
                )),
            ),
        )
    }

    /**
     * demoWorkspace of src/server/demoWorkspace.ts: the demo account's workspace at now, following those of followed that
     * the catalog still has. The new packs and their lists are named demo-<catalogId> and demo-<catalogId>-<n>.
     */
    fun at(now: Instant, official: List<OfficialPack> = Catalog.official): WorkspaceChange {
        var library = WordPacks.convertLibrary(sampleLists(now, weekStart(now)))
        for (catalogId in followed) {
            val entry = official.find { it.catalogId == catalogId } ?: continue
            val ids = entry.lists.indices.map { "demo-$catalogId-${it + 1}" }
            library = FollowedPacks.followOfficialPack(library, official, catalogId, "demo-$catalogId", ids, now)
        }
        val saved = FollowedPacks.withoutFollowedWords(library)
        return WorkspaceChange(
            lists = saved.lists, packs = saved.packs, devices = jsArray(listOf(SAMPLE_DEVICE.copy())),
            interests = jsArray(listOf("programming/linux", "language/en")),
        )
    }
}

private val isoFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** new Date(ms).toISOString() for a time that is not a whole number of milliseconds: Date cuts it. */
fun isoDate(ms: Double): String = isoFormat.format(Instant.ofEpochMilli(ms.toLong()))
