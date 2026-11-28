require "test_helper"

# The demo account's sample (server/internal/workspace/demo_test.go): TestDemoWorkspaceMatchesTypleR against the
# fixture scripts/make-demo-fixture.cjs makes from typle-r's demoWorkspace, TestDemoWeekStart and
# TestDemoWorkspaceIsSaveable.
class DemoWorkspaceTest < ActiveSupport::TestCase
  FIXTURE = Rails.root.join("../server/internal/workspace/testdata/demo-workspace.json")

  # The JSON's text: the same data in the same order of keys.
  def json(value) = Typle::JsonValue.generate(value)

  test "the demo workspace matches typle-r's" do
    fixture = Typle::JsonValue.parse(File.read(FIXTURE))
    change = Typle::DemoWorkspace.build(Time.iso8601(fixture["now"]))
    { "lists" => change.lists, "packs" => change.packs, "devices" => change.devices, "interests" => change.interests }.each do |name, got|
      assert_equal json(fixture[name]), json(got), "#{name} differ from typle-r's"
    end
  end

  # The week starts on Monday 0:00 in Japan, whatever day it is in UTC.
  test "the demo's week start" do
    {
      "2026-11-25T03:00:00Z" => "2026-11-22T15:00:00.000Z", # Wednesday noon in Japan
      "2026-11-22T14:59:59Z" => "2026-11-15T15:00:00.000Z", # Sunday 23:59:59 in Japan
      "2026-11-22T15:00:00Z" => "2026-11-22T15:00:00.000Z", # Monday 0:00 in Japan
      "2026-11-23T04:00:00Z" => "2026-11-22T15:00:00.000Z", # the cron's time, Monday 13:00 in Japan
    }.each do |now, want|
      assert_equal want, Typle::JsDate.to_iso(Typle::DemoWorkspace.week_start(Time.iso8601(now)).to_f), now
    end
  end

  # Every list and pack the demo makes is one a save of it accepts.
  test "the demo workspace is saveable" do
    change = Typle::DemoWorkspace.build(Time.utc(2026, 11, 28, 4))
    assert_equal 4, change.packs.size
    assert_operator change.lists.size, :>=, 4
    body = { "revision" => 0, "lists" => change.lists, "packs" => change.packs, "devices" => change.devices, "interests" => change.interests }
    status, revision, read = Typle::WorkspaceChanges.read(Typle::JsonValue.parse(json(body)))
    assert_equal [:ok, 0], [status, revision], read.inspect
    assert_equal %w[programming/linux language/en], read.interests
  end

  # A catalog without a pack the demo follows: the demo follows the others.
  test "a followed pack the catalog no longer has is left out" do
    official = Typle::Catalog.official.reject { |entry| entry.catalog_id == "pack-english-basic-words" }
    change = Typle::Catalog.stub(:official, official) { Typle::DemoWorkspace.build(Time.utc(2026, 11, 28, 4)) }
    assert_equal %w[pack-demo-git pack-demo-words demo-pack-0b27f311-38aa-40aa-9c29-ea17e374e1fe], change.packs.map { |pack| pack["id"] }
  end
end
