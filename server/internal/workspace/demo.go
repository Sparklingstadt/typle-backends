package workspace

import (
	"math"
	"slices"
	"strconv"
	"time"
)

// The sample the shared demo account starts from and is put back to every day follows src/server/demoWorkspace.ts: the
// two sample lists with a week of practice (src/lib/sampleLists.ts), placed in this week and the one before in Japan,
// two followed official packs and interests already chosen (so the welcome tour is done). TestDemoWorkspaceMatchesTypleR
// checks it against what typle-r makes (scripts/make-demo-fixture.cjs).

// demoFollowed is DEMO_FOLLOWED: the official packs the demo follows, one of programming, one of languages.
var demoFollowed = []string{"pack-0b27f311-38aa-40aa-9c29-ea17e374e1fe", "pack-english-basic-words"}

const (
	minuteMs = 60 * 1000
	dayMs    = 24 * 60 * minuteMs
	// japanMs is Japan's offset from UTC: the cron resets at 4:00 there, and the dashboard's week starts on Monday at 0:00.
	japanMs = 9 * 60 * minuteMs
)

// sampleDevice is SAMPLE_DEVICE.
var sampleDevice = Device{ID: "demo-device", Name: "MacBook", Layout: "US"}

// weekStart is weekStart of demoWorkspace.ts: Monday 0:00 in Japan of the week of now, in milliseconds since the epoch.
func weekStart(now time.Time) int64 {
	japan := now.UnixMilli() + japanMs
	midnight := japan - ((japan%dayMs)+dayMs)%dayMs
	// 1970-01-01 was a Thursday: day 0 has getUTCDay() 4, and (4 + 6) % 7 days have passed since Monday.
	days := (midnight/dayMs + 3) % 7
	return midnight - days*dayMs - japanMs
}

// isoDate is new Date(ms).toISOString() for a time that is not a whole number of milliseconds: Date cuts it.
func isoDate(ms float64) string {
	return time.UnixMilli(int64(math.Trunc(ms))).UTC().Format("2006-01-02T15:04:05.000Z")
}

func sampleWord(input, annotation string) Word {
	return Word{Input: input, Display: input, Annotation: annotation}
}

// sampleRun is `run` of sampleLists.ts: a run of the list at the time at (ms), that went wrong once on each of missed.
func sampleRun(id string, at float64, seconds float64, accuracy float64, wordCount int, missed ...string) Record {
	device := sampleDevice
	mistakes := len(missed)
	record := Record{ID: &id, Time: seconds, Accuracy: &accuracy, Mistakes: &mistakes, WordCount: &wordCount, Device: &device,
		Date: isoDate(at)}
	for _, word := range missed {
		record.Missed = append(record.Missed, MissedWord{Word: word, Count: 1})
	}
	return record
}

// sampleLists is sampleLists of src/lib/sampleLists.ts: the sample lists at now, in the week that starts at weekStart
// (a time no later than now): eight runs spread evenly between its start and now, and three in the week before.
func sampleLists(now time.Time, weekStart int64) []List {
	start, current := float64(weekStart), float64(now.UnixMilli())
	thisWeek := func(slot float64) float64 { return start + (current-start)*slot/9 }
	lastWeek := func(daysBefore float64) float64 { return start - daysBefore*dayMs + 21*60*minuteMs }
	created := isoDate(start - 7*dayMs)
	return []List{
		{
			ID: "demo-git", Name: "よく使う Git コマンド", Group: "Git", Category: "プログラミング", Tags: []string{"Git"}, CreatedAt: created,
			Words: []Word{
				sampleWord("git status", "作業ツリーの状態を見る"), sampleWord("git add -p", "変更を少しずつステージする"),
				sampleWord("git commit --amend", "直前のコミットを直す"), sampleWord("git switch -c", "新しいブランチを作って移る"),
				sampleWord("git log --oneline", "履歴を1行ずつ見る"), sampleWord("git rebase -i", "コミットを並べ替える・まとめる"),
				sampleWord("git stash", "変更を一時的に退避する"),
			},
			Records: []Record{
				sampleRun("demo-git-1", lastWeek(3), 42.8, 91.4, 7, "git rebase -i", "git commit --amend"),
				sampleRun("demo-git-2", lastWeek(1), 38.1, 94.2, 7, "git rebase -i"),
				sampleRun("demo-git-3", thisWeek(1), 33.5, 97.1, 7, "git add -p"),
				sampleRun("demo-git-4", thisWeek(3), 31.9, 97.6, 7, "git rebase -i"),
				sampleRun("demo-git-5", thisWeek(5), 29.4, 100, 7),
				sampleRun("demo-git-6", thisWeek(7), 27.6, 100, 7),
			},
		},
		{
			ID: "demo-words", Name: "ITの英単語", Group: "英単語", Category: "語学", Tags: []string{"英語"}, CreatedAt: created,
			Words: []Word{
				sampleWord("deploy", "配置する・公開する"), sampleWord("deprecate", "非推奨にする"), sampleWord("idempotent", "何度実行しても同じ結果になる"),
				sampleWord("latency", "遅延"), sampleWord("throughput", "処理量"), sampleWord("fallback", "代わりの手段"),
			},
			Records: []Record{
				sampleRun("demo-words-1", lastWeek(2), 35.2, 88.9, 6, "idempotent", "throughput"),
				sampleRun("demo-words-2", thisWeek(2), 30.7, 93.8, 6, "idempotent"),
				sampleRun("demo-words-3", thisWeek(4), 28.3, 95.5, 6, "deprecate"),
				sampleRun("demo-words-4", thisWeek(6), 26.1, 97.0, 6, "idempotent"),
				sampleRun("demo-words-5", thisWeek(8), 24.8, 100, 6),
			},
		},
	}
}

// followOfficialPack follows followOfficialPack (src/lib/packs/catalog.ts, followPack of src/lib/followedPacks.ts): the
// official pack catalogID is added at the end as a followed pack (named （2）, （3）… when its name is taken), with its
// lists in the official order and the ids packID and listIDs, and the library is then made to follow the catalog. It
// is addPackFile of src/lib/packFile.ts for what a followed pack keeps: followOfficial gives the pack its labels and
// each list its name, levels, writing and words, so only what it keeps of the new ones is made here.
func followOfficialPack(packs []Pack, lists []List, official []OfficialPack, catalogID, packID string, listIDs []string,
	now time.Time) ([]Pack, []List, error) {
	at := slices.IndexFunc(official, func(entry OfficialPack) bool { return entry.CatalogID == catalogID })
	if at < 0 {
		return nil, nil, packMissing()
	}
	entry := official[at]
	names := map[string]bool{}
	for _, pack := range packs {
		names[nameKey(pack.Name)] = true
	}
	createdAt := now.UTC().Format("2006-01-02T15:04:05.000Z")
	wanted := trimJS(entry.Pack.Name)
	added := Pack{ID: packID, Name: unique(nil, names, wanted, numbered(wanted)), CreatedAt: createdAt,
		Origin: &Origin{CatalogID: entry.CatalogID, Version: float64(entry.Version), Followed: true}}
	combined := append(slices.Clone(packs), added)
	placed := slices.Clone(lists)
	for n, item := range entry.Lists {
		list := List{ID: listIDs[n], Name: item.Name, PackID: packID, Writing: cloneWriting(item.Writing), Words: plainWords(item.Words),
			Records: []Record{}, CreatedAt: createdAt, Origin: &ListOrigin{ListID: item.ID}}
		if len(item.Levels) > 0 {
			list.Levels = slices.Clone(item.Levels)
		}
		placed = append(placed, list)
	}
	followedPacks, followedLists := followOfficial(combined, placed, official)
	return followedPacks, followedLists, nil
}

// DemoWorkspace is demoWorkspace of src/server/demoWorkspace.ts: the demo account's workspace at now, following those of
// demoFollowed that the catalog still has. The new packs and their lists are named demo-<catalogId> and
// demo-<catalogId>-<n>. It has no store type to return: the caller puts the parts in its change.
func DemoWorkspace(now time.Time) (lists []List, packs []Pack, devices []Device, interests []string, err error) {
	official, err := OfficialPacks()
	if err != nil {
		return nil, nil, nil, nil, err
	}
	packs, lists = convertLibrary(sampleLists(now, weekStart(now)))
	for _, catalogID := range demoFollowed {
		at := slices.IndexFunc(official, func(entry OfficialPack) bool { return entry.CatalogID == catalogID })
		if at < 0 {
			continue
		}
		ids := make([]string, len(official[at].Lists))
		for n := range ids {
			ids[n] = "demo-" + catalogID + "-" + strconv.Itoa(n+1)
		}
		if packs, lists, err = followOfficialPack(packs, lists, official, catalogID, "demo-"+catalogID, ids, now); err != nil {
			return nil, nil, nil, nil, err
		}
	}
	return WithoutFollowedWords(packs, lists), packs, []Device{sampleDevice}, []string{"programming/linux", "language/en"}, nil
}
