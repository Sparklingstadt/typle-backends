package workspace

import (
	"errors"
	"fmt"
	"math/rand/v2"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

// The repair and the check as they were before they looked paths up in sets: each list compared with every earlier
// one of its pack (pathsOverlap). The tests below hold the current ones to the same answers.

// pathsOverlap follows pathsOverlap (src/lib/packEditing.ts): two paths that are equal, or one the start of the other.
func pathsOverlap(a, b []string) bool {
	if len(a) > len(b) {
		a, b = b, a
	}
	return slices.Equal(a, b[:len(a)])
}

func separateLevelsPairwise(lists []List) []List {
	separated := make([]List, len(lists))
	for i, list := range lists {
		separated[i] = collapseLevels(list)
	}
	names := map[string]map[string]bool{}
	for _, list := range separated {
		if names[list.PackID] == nil {
			names[list.PackID] = map[string]bool{}
		}
		names[list.PackID][nameKey(list.Name)] = true
	}
	accepted := map[string][][]string{}
	for i, list := range separated {
		taken := names[list.PackID]
		hasLevels := len(list.Levels) > 0
		limit := MaxListName
		if hasLevels {
			limit = MaxLevel
		}
		base := levelPath(list.Name, list.Levels)
		path := slices.Clone(base)
		nameTaken := func() bool { return !hasLevels && nameKey(path[0]) != nameKey(list.Name) && taken[nameKey(path[0])] }
		overlaps := func() bool {
			return slices.ContainsFunc(accepted[list.PackID], func(q []string) bool { return pathsOverlap(q, path) })
		}
		for count := 2; overlaps() || nameTaken(); count++ {
			path[0] = fit(base[0], fmt.Sprintf("（%d）", count), limit)
		}
		accepted[list.PackID] = append(accepted[list.PackID], path)
		if path[0] == base[0] {
			continue
		}
		if hasLevels {
			separated[i].Levels = path
		} else {
			separated[i].Name = path[0]
			taken[nameKey(path[0])] = true
		}
	}
	return separated
}

func overlapPairwise(lists []List) bool {
	paths := map[string][][]string{}
	for _, list := range lists {
		if len(list.Levels) > MaxLevels {
			continue
		}
		path := levelPath(list.Name, list.Levels)
		if slices.ContainsFunc(paths[list.PackID], func(other []string) bool { return pathsOverlap(other, path) }) {
			return true
		}
		paths[list.PackID] = append(paths[list.PackID], path)
	}
	return false
}

// randomLists makes lists whose names and levels collide often: few letters, both cases, spaces at the ends, names of
// the form 名前（2） that a renaming would make, and names at the limit, which a number cuts.
func randomLists(r *rand.Rand, levels int) []List {
	word := func() string {
		long := strings.Repeat("あ", MaxLevel-2)
		return []string{"a", "A", "b", " a", "a ", "a（2）", "A（2）", "a（3）", "b（2）", "a（2）（2）", "", long + "a", long + "A", long + "b",
			long[:len(long)-3] + "（2）"}[r.IntN(15)]
	}
	lists := make([]List, r.IntN(14))
	for i := range lists {
		lists[i] = List{ID: fmt.Sprint(i), Name: word(), PackID: []string{"p", "q"}[r.IntN(2)]}
		for n := r.IntN(levels + 1); n > 0; n-- {
			lists[i].Levels = append(lists[i].Levels, word())
		}
	}
	return lists
}

func TestSeparateLevelsAnswersAsPairwise(t *testing.T) {
	r := rand.New(rand.NewPCG(1, 2))
	for range 20000 {
		lists := randomLists(r, 3)
		if got, want := separateLevels(nil, slices.Clone(lists)), separateLevelsPairwise(slices.Clone(lists)); !reflect.DeepEqual(got, want) {
			t.Fatalf("separateLevels(%+v)\n got %+v\nwant %+v", lists, got, want)
		}
	}
}

func TestCheckPacksOverlapAnswersAsPairwise(t *testing.T) {
	r := rand.New(rand.NewPCG(3, 4))
	packs := []Pack{{ID: "p", Name: "p"}, {ID: "q", Name: "q"}}
	conflicts := 0
	for range 20000 {
		lists := randomLists(r, MaxLevels)
		// CheckPacks refuses a name used twice in a pack before it looks at the paths, so the names are told apart.
		for i := range lists {
			lists[i].Name += fmt.Sprintf("#%d", i)
		}
		for _, id := range []string{"p", "q"} {
			if !slices.ContainsFunc(lists, func(list List) bool { return list.PackID == id }) {
				lists = append(lists, List{ID: "only-" + id, Name: "only", PackID: id})
			}
		}
		var refusal *Error
		got := errors.As(CheckPacks(packs, lists), &refusal) && refusal.Key == "levelsConflict"
		if want := overlapPairwise(lists); got != want {
			t.Fatalf("CheckPacks(%+v) conflict = %v, want %v", lists, got, want)
		}
		if got {
			conflicts++
		}
	}
	if conflicts < 1000 {
		t.Fatalf("only %d of the libraries had overlapping paths", conflicts)
	}
}

// A body of 1 MiB holds about ten thousand small lists. Repairing them must not take the time of comparing each with
// every other, and is given up (listLimit) rather than trying names without end.
func TestDecodeBoundsTheWorkOfManyLists(t *testing.T) {
	body := func(count int, item func(n int) string) []byte {
		var b strings.Builder
		b.WriteString("[")
		for n := range count {
			if n > 0 {
				b.WriteString(",")
			}
			b.WriteString(item(n))
		}
		b.WriteString("]")
		return []byte(b.String())
	}
	cases := []struct {
		name  string
		lists []byte
		key   string
	}{
		{"one name, each in its own pack", body(10000, func(n int) string {
			return fmt.Sprintf(`{"id":"%d","name":"a","createdAt":"","words":[{"input":"a","display":"a","annotation":""}],"records":[]}`, n)
		}), "listLimit"},
		{"one level in one pack", body(7000, func(n int) string {
			return fmt.Sprintf(`{"id":"%d","name":"n%d","packId":"pack-0","levels":["x"],"createdAt":"","words":[{"input":"a","display":"a","annotation":""}],"records":[]}`, n, n)
		}), "listLimit"},
		{"different names", body(10000, func(n int) string {
			return fmt.Sprintf(`{"id":"%d","name":"n%d","createdAt":"","words":[{"input":"a","display":"a","annotation":""}],"records":[]}`, n, n)
		}), ""},
	}
	for _, c := range cases {
		start := time.Now()
		_, err := Decode(c.lists, []byte("[]"), []byte("[]"))
		var refusal *Error
		if c.key == "" && err != nil || c.key != "" && (!errors.As(err, &refusal) || refusal.Key != c.key) {
			t.Errorf("%s: Decode = %v, want %q", c.name, err, c.key)
		}
		if took := time.Since(start); took > 5*time.Second {
			t.Errorf("%s: Decode took %v", c.name, took)
		} else {
			t.Logf("%s: %v", c.name, took)
		}
	}
}

func TestDecodeRefusesFollowedPacksPastWhatItFills(t *testing.T) {
	official, err := OfficialPacks()
	if err != nil {
		t.Fatal(err)
	}
	library := func(count int) (lists, packs []byte) {
		var l, p strings.Builder
		l.WriteString("[")
		p.WriteString("[")
		for n := range count {
			if n > 0 {
				l.WriteString(",")
				p.WriteString(",")
			}
			fmt.Fprintf(&p, `{"id":"p%d","name":"p%d","createdAt":"","origin":{"catalogId":%q,"version":1,"followed":true}}`, n, n, official[0].CatalogID)
			fmt.Fprintf(&l, `{"id":"l%d","name":"l","packId":"p%d","createdAt":"","words":[],"records":[],"origin":{"listId":%q}}`, n, n, official[0].Lists[0].ID)
		}
		l.WriteString("]")
		p.WriteString("]")
		return []byte(l.String()), []byte(p.String())
	}
	lists, packs := library(maxFollowedDecoded)
	if _, err := Decode(lists, []byte("[]"), packs); err != nil {
		t.Fatalf("Decode of %d followed packs: %v", maxFollowedDecoded, err)
	}
	lists, packs = library(maxFollowedDecoded + 1)
	var refusal *Error
	if _, err := Decode(lists, []byte("[]"), packs); !errors.As(err, &refusal) || refusal.Key != "followLimit" {
		t.Fatalf("Decode of %d followed packs = %v, want followLimit", maxFollowedDecoded+1, err)
	}
}

// The names tried stay far below maxRenames for the largest library a save accepts.
func TestRepairOfTheLargestLibraryIsWithinTheWork(t *testing.T) {
	lists := make([]List, MaxLists)
	for i := range lists {
		lists[i] = List{ID: fmt.Sprint(i), Name: "a", PackID: "p", Levels: []string{"x"}}
	}
	work := &renames{}
	repairLibrary(work, []Pack{{ID: "p", Name: "p"}}, lists)
	if work.err() != nil || work.tried > maxRenames/5 {
		t.Fatalf("tried %d names of %d", work.tried, maxRenames)
	}
}
