# The repair of a library as it was before the pairwise scans became set lookups: every list compared with all earlier
# paths of its pack, the members of a group and the lists of a followed pack looked up by scanning all lists, and no
# limit on the retries. Kept only to hold Typle::WordPacks and Typle::FollowedPacks to the same answers
# (repair_work_test.rb); what did not change is called in Typle::WordPacks.
module QuadraticReference
  W = Typle::WordPacks

  module_function

  def unique(taken, wanted, variant)
    value = wanted
    count = 2
    while taken.include?(Typle::Js.lower(value))
      value = variant.(count)
      count += 1
    end
    taken << Typle::Js.lower(value)
    value
  end

  def paths_overlap?(a, b)
    short, long = a.size <= b.size ? [a, b] : [b, a]
    short.each_index.all? { |i| short[i] == long[i] }
  end

  def separate_levels(library)
    lists = library.lists.map { |list| W.collapse_levels(list) }
    names = Hash.new { |hash, key| hash[key] = Set.new }
    lists.each { |list| names[list["packId"]] << W.name_key(list["name"]) }
    accepted = Hash.new { |hash, key| hash[key] = [] }
    Typle::Library.new(library.packs, lists.map do |list|
      pack_id = list["packId"]
      paths = accepted[pack_id]
      taken = names[pack_id]
      has_levels = list["levels"].is_a?(Array) && !list["levels"].empty?
      base = W.level_path(list)
      path = base.dup
      name = list["name"]
      name_taken = -> { !has_levels && W.name_key(path[0]) != W.name_key(name) && taken.include?(W.name_key(path[0])) }
      count = 2
      while paths.any? { |other| paths_overlap?(other, path) } || name_taken.()
        path[0] = W.fit(base[0], "（#{count}）", has_levels ? Typle::Limits::MAX_LEVEL : Typle::Limits::MAX_LIST_NAME)
        count += 1
      end
      paths << path
      if path[0] == base[0] then list
      elsif has_levels then list.merge("levels" => path)
      else
        taken << W.name_key(path[0])
        list.merge("name" => path[0])
      end
    end)
  end

  def convert_library(lists)
    packs = []
    pack_of = {}
    names = Set.new
    pack_ids = lists.map do |list|
      group = W.group_of(list)
      key = group && !group.empty? ? "group:#{group}" : "list:#{list["id"]}"
      next pack_of[key]["id"] if pack_of.key?(key)

      members = group && !group.empty? ? lists.select { |other| W.group_of(other) == group } : [list]
      oldest = members.reduce { |a, b| Typle::JsDate.parse(b["createdAt"]) < Typle::JsDate.parse(a["createdAt"]) ? b : a }
      wanted = group && !group.empty? ? group : Typle::Js.trim(list["name"])
      pack = { "id" => "pack-#{list["id"]}", "name" => unique(names, wanted, W.numbered(wanted)) }
      pack.merge!(W.labels_of(list["category"], members.flat_map { |member| W.strings(member["tags"]) || [] }))
      pack["createdAt"] = oldest["createdAt"]
      pack_of[key] = pack
      packs << pack
      pack["id"]
    end
    separate_levels(Typle::Library.new(packs, lists.each_with_index.map { |list, i| W.without_labels(list).merge("packId" => pack_ids[i]) }))
  end

  def repair_library(library)
    packs = library.packs.map(&:dup)
    by_id = packs.to_h { |pack| [pack["id"], pack] }
    placed = library.lists.map do |list|
      pack_id = list["packId"]
      next list if pack_id.is_a?(String) && by_id.key?(pack_id)

      id = "pack-#{list["id"]}"
      unless by_id.key?(id)
        pack = { "id" => id, "name" => Typle::Js.trim(list["name"]), "createdAt" => list["createdAt"] }
        by_id[id] = pack
        packs << pack
      end
      list.merge("packId" => id)
    end
    lists = placed.map do |list|
      pack = by_id[list["packId"]]
      pack_tags = pack["tags"]
      if !Typle::Value.truthy?(pack["category"]) && (pack_tags.nil? || pack_tags.empty?)
        pack.merge!(W.normalize_labels(list["category"], W.strings(list["tags"])))
      end
      W.without_labels(list)
    end
    used = lists.to_set { |list| list["packId"] }
    names = Set.new
    kept = packs.select { |pack| used.include?(pack["id"]) }.map do |pack|
      name = Typle::Js.trim(pack["name"])
      pack.merge("name" => unique(names, name, W.numbered(name)))
    end
    list_names = Hash.new { |hash, key| hash[key] = Set.new }
    separate_levels(Typle::Library.new(kept, lists.map do |list|
      name = Typle::Js.trim(list["name"])
      list.merge("name" => unique(list_names[list["packId"]], name, W.numbered(name)))
    end))
  end

  # The checks of levels at the end of validate_library (the checks before them did not change).
  def validate_levels(library)
    paths = Hash.new { |hash, key| hash[key] = [] }
    library.lists.each do |list|
      raise Typle::AppError, "tooManyLevels" if (list["levels"]&.size || 0) > Typle::Limits::MAX_LEVELS

      mine = paths[list["packId"]]
      raise Typle::AppError, "levelsConflict" if mine.any? { |path| paths_overlap?(path, W.level_path(list)) }

      mine << W.level_path(list)
    end
  end

  def follow_official(library, official)
    followed = ->(pack) { Typle::FollowedPacks.followed?(pack) }
    catalog = official.to_h { |entry| [entry.catalog_id, entry] }
    kept = library.packs.select do |pack|
      origin = pack["origin"]
      if Typle::Value.truthy?(origin)
        followed.(pack) && catalog.key?(Typle::Value.prop(origin, "catalogId"))
      else
        !catalog.key?(pack["id"])
      end
    end
    packs = []
    synced = {}
    kept.each do |pack|
      unless followed.(pack)
        packs << pack
        next
      end
      entry = catalog[pack["origin"]["catalogId"]]
      rest = pack.except("description", "category", "tags")
      %w[description category].each { |key| rest[key] = entry.pack[key] if entry.pack[key].is_a?(String) && !entry.pack[key].empty? }
      rest["tags"] = entry.pack["tags"].dup if entry.pack["tags"].is_a?(Array) && !entry.pack["tags"].empty?
      packs << rest
      pack_id = pack["id"]
      mine = library.lists.select { |list| list["packId"] == pack_id }
      synced[pack_id] = entry.lists.map do |item|
        found = mine.find { |list| Typle::Value.prop(list["origin"], "listId") == item["id"] }
        base = found || {
          "id" => "#{pack_id}:#{item["id"]}", "packId" => pack_id, "records" => [], "createdAt" => item["createdAt"],
          "origin" => { "listId" => item["id"] },
        }
        list = base.except("levels", "writing")
        list["name"] = item["name"]
        list["levels"] = item["levels"].dup if item["levels"].is_a?(Array) && !item["levels"].empty?
        list["writing"] = item["writing"].dup if item["writing"].is_a?(Hash)
        list["words"] = item["words"].map(&:dup)
        list
      end
    end
    by_id = packs.to_h { |pack| [pack["id"], pack] }
    placed = Set.new
    lists = library.lists.flat_map do |list|
      pack = by_id[list["packId"]]
      next [] if pack.nil?

      id = pack["id"]
      next [list] unless synced.key?(id)
      next [] unless placed.add?(id)

      synced[id]
    end
    Typle::Library.new(packs, lists)
  end
end
