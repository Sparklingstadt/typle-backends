module Typle
  # The sample the shared demo account starts from and is put back to every day (src/server/demoWorkspace.ts and
  # src/lib/sampleLists.ts; server/internal/workspace/demo.go): the two sample lists with a week of practice, placed in
  # this week and the one before in Japan, two followed official packs and interests already chosen (so the welcome tour
  # is done). test/lib/demo_workspace_test.rb checks it against what typle-r makes (scripts/make-demo-fixture.cjs).
  module DemoWorkspace
    # DEMO_FOLLOWED: the official packs the demo follows, one of programming, one of languages.
    FOLLOWED = %w[pack-0b27f311-38aa-40aa-9c29-ea17e374e1fe pack-english-basic-words].freeze
    INTERESTS = %w[programming/linux language/en].freeze

    MINUTE = 60 * 1000
    DAY = 24 * 60 * MINUTE
    # JAPAN: Japan's offset from UTC; the cron resets at 4:00 there, and the dashboard's week starts on Monday at 0:00.
    JAPAN = 9 * 60 * MINUTE

    # SAMPLE_DEVICE.
    def self.sample_device = { "id" => "demo-device", "name" => "MacBook", "layout" => "US" }

    module_function

    # weekStart: Monday 0:00 in Japan of the week of now, in milliseconds since the epoch.
    def week_start(now)
      japan = CookieCache.millis(now) + JAPAN
      midnight = japan - (japan % DAY)
      # 1970-01-01 was a Thursday: day 0 has getUTCDay() 4, and (4 + 6) % 7 days have passed since Monday.
      midnight - ((((midnight / DAY) + 4) + 6) % 7 * DAY) - JAPAN
    end

    # new Date(at).toISOString() for a time in milliseconds, which Date cuts to a whole millisecond.
    def iso(at) = JsDate.to_iso(at.to_f)

    def word(input, annotation) = { "input" => input, "display" => input, "annotation" => annotation }

    # `run` of sampleLists.ts: a run of the list at the time at, that went wrong once on each of missed.
    def run(id, at, time, accuracy, word_count, missed = [])
      record = { "id" => id, "time" => time, "accuracy" => accuracy, "mistakes" => missed.size, "wordCount" => word_count,
                 "date" => iso(at), "device" => sample_device }
      record["missed"] = missed.map { |word| { "word" => word, "count" => 1 } } unless missed.empty?
      record
    end

    # sampleLists: the sample lists at now, in the week that starts at start (a time no later than now): eight runs
    # spread evenly between its start and now, and three in the week before.
    def sample_lists(now, start)
      current = CookieCache.millis(now)
      this_week = ->(slot) { start + ((current - start) * slot / 9.0) }
      last_week = ->(days_before) { start - (days_before * DAY) + (21 * 60 * MINUTE) }
      created = iso(start - (7 * DAY))
      [
        {
          "id" => "demo-git", "name" => "よく使う Git コマンド", "group" => "Git", "category" => "プログラミング", "tags" => ["Git"], "createdAt" => created,
          "words" => [
            word("git status", "作業ツリーの状態を見る"), word("git add -p", "変更を少しずつステージする"),
            word("git commit --amend", "直前のコミットを直す"), word("git switch -c", "新しいブランチを作って移る"),
            word("git log --oneline", "履歴を1行ずつ見る"), word("git rebase -i", "コミットを並べ替える・まとめる"),
            word("git stash", "変更を一時的に退避する"),
          ],
          "records" => [
            run("demo-git-1", last_week.(3), 42.8, 91.4, 7, ["git rebase -i", "git commit --amend"]),
            run("demo-git-2", last_week.(1), 38.1, 94.2, 7, ["git rebase -i"]),
            run("demo-git-3", this_week.(1), 33.5, 97.1, 7, ["git add -p"]),
            run("demo-git-4", this_week.(3), 31.9, 97.6, 7, ["git rebase -i"]),
            run("demo-git-5", this_week.(5), 29.4, 100, 7),
            run("demo-git-6", this_week.(7), 27.6, 100, 7),
          ],
        },
        {
          "id" => "demo-words", "name" => "ITの英単語", "group" => "英単語", "category" => "語学", "tags" => ["英語"], "createdAt" => created,
          "words" => [
            word("deploy", "配置する・公開する"), word("deprecate", "非推奨にする"), word("idempotent", "何度実行しても同じ結果になる"),
            word("latency", "遅延"), word("throughput", "処理量"), word("fallback", "代わりの手段"),
          ],
          "records" => [
            run("demo-words-1", last_week.(2), 35.2, 88.9, 6, %w[idempotent throughput]),
            run("demo-words-2", this_week.(2), 30.7, 93.8, 6, ["idempotent"]),
            run("demo-words-3", this_week.(4), 28.3, 95.5, 6, ["deprecate"]),
            run("demo-words-4", this_week.(6), 26.1, 97, 6, ["idempotent"]),
            run("demo-words-5", this_week.(8), 24.8, 100, 6),
          ],
        },
      ]
    end

    # followOfficialPack of src/lib/packs/catalog.ts (followPack of src/lib/followedPacks.ts): the official pack
    # catalog_id is added at the end as a followed pack (named （2）, （3）… when its name is taken), with its lists in
    # the official order and the ids pack_id and list_ids, each tied to its official list, and the library is then made
    # to follow the catalog. It is addPackFile of src/lib/packFile.ts for what a followed pack keeps: follow_official
    # gives the pack its labels and each list its name, levels, writing and words.
    def follow_official_pack(library, official, catalog_id, pack_id, list_ids, now)
      entry = official.find { |item| item.catalog_id == catalog_id } or raise AppError, "packDeleted"
      created_at = iso(CookieCache.millis(now))
      names = library.packs.to_set { |pack| WordPacks.name_key(pack["name"]) }
      wanted = Js.trim(entry.pack["name"])
      pack = {
        "id" => pack_id, "name" => WordPacks.unique(names, wanted, WordPacks.numbered(wanted), WordPacks::Work.new),
        "origin" => { "catalogId" => entry.catalog_id, "version" => entry.version, "followed" => true }, "createdAt" => created_at,
      }
      lists = entry.lists.each_with_index.map do |item, n|
        { "id" => list_ids[n], "name" => Js.trim(item["name"]), "packId" => pack_id, "words" => [], "records" => [],
          "createdAt" => created_at, "origin" => { "listId" => item["id"] } }
      end
      FollowedPacks.follow_official(Library.new(library.packs + [pack], library.lists + lists), official)
    end

    # demoWorkspace: the demo account's workspace at now as a change of every part, following those of FOLLOWED that the
    # catalog still has. The new packs and their lists are named demo-<catalogId> and demo-<catalogId>-<n>.
    def build(now)
      official = Catalog.official
      library = WordPacks.convert_library(sample_lists(now, week_start(now)))
      FOLLOWED.each do |catalog_id|
        entry = official.find { |item| item.catalog_id == catalog_id } or next
        ids = entry.lists.each_index.map { |n| "demo-#{catalog_id}-#{n + 1}" }
        library = follow_official_pack(library, official, catalog_id, "demo-#{catalog_id}", ids, now)
      end
      saved = FollowedPacks.without_followed_words(library)
      WorkspaceChange.new(saved.lists, saved.packs, [sample_device], INTERESTS.dup)
    end
  end
end
