module Typle
  # The figures of the weekly report mail (src/lib/weeklyReport.ts; server/internal/workspace/weekly.go). A day here is a Date
  # of the reader's time zone, and a week is seven of them, named by its Monday.
  #
  # week is the Monday; count, seconds, days and accuracy (the average of the normal typing runs, nil when there were none)
  # are the week's Totals; previous those of the week before, nil when nothing was practised in it; day_seconds the seconds
  # practised on each day, Monday first; lists ([name, runs]) those with the most runs and words ([text, mistakes]) those
  # with the most mistakes.
  WeeklyReport = Struct.new(:week, :totals, :previous, :day_seconds, :lists, :words, keyword_init: true) do
    delegate :count, :seconds, :days, :accuracy, to: :totals

    class << self
      # The time zone name stands for (isTimeZone), in any case as Intl takes it, or an offset (+09:00, +0900, +09); nil for
      # one that is not known.
      def time_zone(name)
        return nil if name.empty? || Js.length(name) > 100

        if (match = WeeklyReport::OFFSET.match(name))
          seconds = ((match[2].to_i * 60) + match[3].to_i) * 60
          return WeeklyReport::FixedOffset.new(match[1] == "-" ? -seconds : seconds)
        end
        known = zone_names[name.downcase]
        known && TZInfo::Timezone.get(known)
      end

      # The Date at time (a Time) in zone.
      def day_of(time, zone) = (time.getutc + zone.utc_to_local(time.getutc).utc_offset).to_date

      # lastEndedWeek: the Monday of the latest week that is over in zone.
      def last_ended_week(now, zone) = day_of(now, zone).then { |today| today - ((today.wday + 6) % 7) - 7 }

      # weeklyReport: the report of the week that starts on the Monday week, or nil when nothing was practised in it.
      def build(lists, week, zone)
        by_day = Hash.new { |days, day| days[day] = [] }
        lists.each { |list| list["records"].each { |record| by_day[day_of(Time.at(JsDate.parse(record["date"]).to_i.fdiv(1000).to_r), zone)] << record } }
        split = ->(monday) { Array.new(7) { |n| by_day.fetch(monday + n, []) } }
        days = split.(week)
        totals = totals_of(days)
        return nil if totals.count.zero?

        previous = totals_of(split.(week - 7))
        # By identity: two runs may be saved alike.
        in_week = Set.new.compare_by_identity.merge(days.flatten(1))
        practised = lists.map { |list| [list, list["records"].select { |record| in_week.include?(record) }] }.reject { |_, records| records.empty? }
        new(week: week, totals: totals, previous: previous.count.zero? ? nil : previous, day_seconds: days.map { |day| add(day) { |record| record["time"] } },
            lists: most(practised.map { |list, records| [list["name"], records.size] }, 3),
            words: most(practised.flat_map { |list, records| missed_in(list, records) }, 5))
      end

      private

      # The names of the time zone database by their lower case.
      def zone_names = @zone_names ||= TZInfo::Timezone.all_identifiers.to_h { |name| [name.downcase, name] }

      # The sum as a loop of JavaScript adds it (Ruby's sum corrects the rounding of floats).
      def add(items) = items.reduce(0.0) { |total, item| total + yield(item) }

      def totals_of(days)
        records = days.flatten(1)
        accuracies = records.reject { |record| record["mode"] }.filter_map { |record| record["accuracy"] }
        WeeklyReport::Totals.new(records.size, add(records) { |record| record["time"] }, days.count(&:any?),
                                 accuracies.empty? ? nil : add(accuracies, &:itself) / accuracies.size)
      end

      # The first of [name, count] with the highest counts, in their order where the counts are the same.
      def most(items, size) = items.each_with_index.sort_by { |(_, count), at| [-count, at] }.first(size).map(&:first)

      # The mistakes of the week in the words list still has, by their text on one line. Handwriting has none to count.
      def missed_in(list, records)
        counts = Hash.new(0)
        records.each do |record|
          next if record["mode"] == "writing"

          record["missed"]&.each { |missed| counts[missed["word"]] += missed["count"] }
        end
        counts.filter_map do |input, count|
          word = list["words"].find { |item| item["input"] == input }
          word && [Js.trim(word["display"].gsub(WeeklyReport::LINE_END, " ")), count]
        end
      end
    end
  end

  WeeklyReport::Totals = Struct.new(:count, :seconds, :days, :accuracy)
  WeeklyReport::OFFSET = /\A([+-])([01][0-9]|2[0-3])(?::?([0-5][0-9]))?\z/
  WeeklyReport::LINE_END = /#{Js::SPACE}*\n#{Js::SPACE}*/

  # A time zone that is only an offset, as day_of asks one.
  WeeklyReport::FixedOffset = Struct.new(:seconds) do
    def utc_to_local(time) = time.getlocal(seconds)
  end
end
