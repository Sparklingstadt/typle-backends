require "test_helper"
require_relative "quadratic_reference"

# The repair of a library looks names and levels up in sets and stops past a number of retries
# (Typle::WordPacks::MAX_RETRIES): the answers are those of the scans it had before (QuadraticReference), and a save
# of thousands of lists is refused quickly.
class RepairWorkTest < ActiveSupport::TestCase
  W = Typle::WordPacks
  WORD = { "display" => "a", "input" => "a", "annotation" => "" }.freeze
  # Few names, so that they repeat: in both cases, with spaces around them, already numbered, and at the limits of a
  # name (200) and of a level (50), where the number takes the place of the last characters.
  NAMES = ["a", "A", "b", " a ", "a（2）", "A（2）", "a（3）", "x" * 200, "X" * 200, "x" * 199, "#{"x" * 196}（2）", "é" * 200].freeze
  LEVELS = ["a", "A", "b", "a（2）", "a・b", " a", "・", "l" * 50, "L" * 50, "#{"l" * 46}（2）"].freeze

  # What a call answers: its value, or the error it raises.
  def outcome
    yield
  rescue Typle::AppError, Typle::PlainError => e
    [e.class.name, e.message]
  end

  def shape(library) = { "packs" => library.packs, "lists" => library.lists }

  def random_levels(random, most)
    case random.rand(4)
    when 0 then nil
    when 1 then []
    when 2 then [LEVELS.sample(random: random)]
    else Array.new(random.rand(2..most)) { LEVELS.sample(random: random) }
    end
  end

  def random_library(random)
    packs = Array.new(random.rand(0..4)) do |index|
      pack = { "id" => "p#{index}", "name" => NAMES.sample(random: random), "createdAt" => "2026-09-0#{random.rand(1..9)}" }
      pack["category"] = "c" if random.rand(4).zero?
      pack["tags"] = %w[t u].first(random.rand(1..2)) if random.rand(4).zero?
      pack
    end
    lists = Array.new(random.rand(0..40)) do |index|
      list = { "id" => "l#{index}", "name" => NAMES.sample(random: random), "createdAt" => "2026-09-0#{random.rand(1..9)}",
               "words" => [WORD], "records" => [] }
      # A pack of the library, a pack that is not there (shared by some lists), or none.
      pack_id = [*packs.map { |pack| pack["id"] }, "gone", nil].sample(random: random)
      list["packId"] = pack_id if pack_id
      levels = random_levels(random, 3)
      list["levels"] = levels if levels
      list["group"] = [" g ", "g", "G", "", "a"].sample(random: random) if random.rand(3).zero?
      list["category"] = "k" if random.rand(5).zero?
      list["tags"] = ["T", "t", " v"].first(random.rand(1..3)) if random.rand(5).zero?
      list
    end
    Typle::Library.new(packs, lists)
  end

  test "random libraries are repaired, converted and checked as the pairwise scans did" do
    random = Random.new(20261129)
    renamed = 0
    1200.times do |round|
      library = random_library(random)
      copy = Typle::Value.deep_copy(shape(library))
      expected = outcome { shape(QuadraticReference.repair_library(library)) }
      assert_equal expected, outcome { shape(W.repair_library(library)) }, "repair #{round}"
      assert_equal copy, shape(library), "repair #{round} changed what it was given"
      renamed += 1 if expected["lists"] != library.lists
      assert_equal outcome { shape(QuadraticReference.convert_library(library.lists)) },
                   outcome { shape(W.convert_library(library.lists)) }, "convert #{round}"
      assert_equal outcome { shape(QuadraticReference.separate_levels(library)) }, outcome { shape(W.separate_levels(library)) },
                   "levels #{round}"
      # The repaired library passes the checks before the levels, so validate_library answers what the levels answer.
      repaired = Typle::Library.new(expected["packs"], expected["lists"])
      assert_equal :passed, outcome { W.validate_library(repaired).then { :passed } }, "repaired #{round}"
      mixed = Typle::Library.new(repaired.packs, repaired.lists.map do |list|
        levels = random_levels(random, 2)
        levels ? list.merge("levels" => levels) : list.except("levels")
      end)
      assert_equal outcome { QuadraticReference.validate_levels(mixed).then { :passed } },
                   outcome { W.validate_library(mixed).then { :passed } }, "check #{round}"
    end
    assert_operator renamed, :>, 300, "the libraries seldom needed a repair"
  end

  test "random level paths overlap as comparing them pair by pair says" do
    random = Random.new(7)
    overlaps = 0
    3000.times do |round|
      accepted = []
      paths = W::Paths.new
      20.times do
        path = Array.new(random.rand(1..4)) { %w[a b A].sample(random: random) }
        expected = accepted.any? { |other| QuadraticReference.paths_overlap?(other, path) }
        assert_equal expected, paths.overlap?(path), "round #{round}: #{path} after #{accepted}"
        overlaps += 1 if expected
        next if expected && random.rand(2).zero?

        accepted << path
        paths << path
      end
    end
    assert_operator overlaps, :>, 5000
  end

  test "random followed packs are filled from the catalog as scanning the lists for each pack did" do
    random = Random.new(11)
    official = Typle::Catalog.official.first(4)
    kept = 0
    1500.times do |round|
      packs = Array.new(random.rand(0..6)) do |index|
        pack = { "id" => "p#{index}", "name" => "P#{index}", "createdAt" => "2026-09-06" }
        entry = official.sample(random: random)
        case random.rand(4)
        when 0 then pack["origin"] = { "catalogId" => entry.catalog_id, "version" => 1, "followed" => true }
        when 1 then pack["origin"] = { "catalogId" => "gone", "version" => 1, "followed" => true }
        when 2 then pack["origin"] = { "catalogId" => entry.catalog_id, "version" => 1 }
        end
        pack
      end
      lists = Array.new(random.rand(0..30)) do |index|
        list = { "id" => "l#{index}", "name" => "L#{index}", "packId" => "p#{random.rand(0..7)}", "createdAt" => "2026-09-06",
                 "words" => [WORD], "records" => [] }
        list["origin"] = { "listId" => official.sample(random: random).lists.sample(random: random)["id"] } if random.rand(2).zero?
        list
      end
      library = Typle::Library.new(packs, lists)
      expected = QuadraticReference.follow_official(library, official)
      assert_equal shape(expected), shape(Typle::FollowedPacks.follow_official(library, official)), "round #{round}"
      kept += expected.lists.count { |item| lists.any? { |sent| sent["id"] == item["id"] } && item["origin"] && item["words"] != [WORD] }
    end
    assert_operator kept, :>, 100, "few lists of a followed pack were found again"
  end

  # A list as small as a save takes one, so that ten thousand fit in a body.
  def list(index, fields = {})
    { "id" => index.to_s(36), "name" => "n#{index}", "createdAt" => "", "words" => [WORD], "records" => [] }.merge(fields)
  end

  # What PUT /api/workspace does with a body up to the store: [the key it is refused with, the seconds it took].
  def refused(body)
    started = Process.clock_gettime(Process::CLOCK_MONOTONIC)
    status, _, change = Typle::WorkspaceChanges.read(body.merge("revision" => 0))
    assert_equal :ok, status
    error = assert_raises(Typle::AppError) { Typle::WorkspaceChanges.encode(change) }
    [error.key, Process.clock_gettime(Process::CLOCK_MONOTONIC) - started]
  end

  # About what a body of 1 MiB (ApplicationController::MAX_BODY_BYTES) holds.
  test "a save of thousands of lists or followed packs is refused before it costs much" do
    pack = { "id" => "p", "name" => "P", "createdAt" => "2026-09-06" }
    catalog_id = Typle::Catalog.official.first.catalog_id
    bodies = {
      # Each list becomes a pack of its own, all of one name.
      "10,000 lists of one name" => [{ "lists" => Array.new(10_000) { |i| list(i, "name" => "s") } }, "listLimit"],
      # Several levels are joined into one, the same for every list.
      "7,000 lists of one level in a pack" =>
        [{ "packs" => [pack], "lists" => Array.new(7000) { |i| list(i, "packId" => "p", "levels" => %w[a b]) } }, "listLimit"],
      "5,000 followed packs" => [{
        "packs" => Array.new(5000) { |i| pack.merge("id" => "p#{i}", "name" => "P#{i}", "origin" => { "catalogId" => catalog_id, "version" => 1, "followed" => true }) },
        "lists" => Array.new(5000) { |i| list(i, "packId" => "p#{i}") },
      }, "followLimit"],
    }
    bodies.each do |name, (body, key)|
      answered, seconds = refused(body)
      assert_equal key, answered, name
      # The scans took tens of seconds; the bound is loose so that a slow machine passes.
      assert_operator seconds, :<, 5, name
      puts "#{name}: #{key} after #{seconds.round(2)}s" if ENV["TYPLE_TEST_TIMES"]
    end
  end

  test "what a library within the limits needs is far from the limit of retries" do
    lists = Array.new(Typle::Limits::MAX_LISTS) { |i| list(i, "name" => "same", "packId" => "p", "levels" => %w[a b]) }
    repaired = W.repair_library(Typle::Library.new([{ "id" => "p", "name" => "P", "createdAt" => "2026-09-06" }], lists))
    assert_equal shape(QuadraticReference.repair_library(Typle::Library.new([{ "id" => "p", "name" => "P", "createdAt" => "2026-09-06" }], lists))), shape(repaired)
    assert_equal "same（150）", repaired.lists.last["name"]
    assert_equal 150, repaired.lists.map { |item| item["name"] }.uniq.size
    assert_equal ["a・b（150）"], repaired.lists.last["levels"]
    work = W::Work.new
    W::MAX_RETRIES.times { work.retry! }
    assert_equal "listLimit", assert_raises(Typle::AppError) { work.retry! }.key
  end

  test "a library of a thousand followed packs is still filled, one more is refused" do
    official = Typle::Catalog.official.first(1)
    packs = Array.new(1001) { |i| { "id" => "p#{i}", "origin" => { "catalogId" => "gone", "version" => 1, "followed" => true } } }
    assert_empty Typle::FollowedPacks.follow_official(Typle::Library.new(packs.first(1000), []), official).packs
    assert_equal "followLimit", assert_raises(Typle::AppError) { Typle::FollowedPacks.follow_official(Typle::Library.new(packs, []), official) }.key
  end
end
