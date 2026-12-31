module Typle
  # The weekly report as a mail, in HTML and in plain text, byte for byte as src/server/weeklyReportMail.ts writes it
  # (server/internal/mail/language.go and weekly.go).
  module WeeklyMail
    # How a language writes the report's numbers and dates, as the ICU of typle-r's Node.js does (weekly_mail_test.rb checks
    # every month and day against it). long is a day with its month and weekday, short its numbers alone; months are the
    # forms a day's month takes in long (none where it is a number), days are Monday first.
    Language = Struct.new(:group, :decimal, :long, :short, :months, :days, :form) do
      def weekday(day) = days[day.cwday - 1]

      def date(pattern, day)
        format(pattern, d: day.day, dd: day.day.to_s.rjust(2, "0"), m: day.month, mm: day.month.to_s.rjust(2, "0"),
                        month: months && months[day.month - 1], w: weekday(day))
      end

      # toLocaleString of a whole number or one with a tenth, not below zero.
      def number(value)
        whole, tenth = Js.number(value).split(".")
        whole = whole.reverse.scan(/.{1,3}/).map(&:reverse).reverse.join(group)
        tenth ? "#{whole}#{decimal}#{tenth}" : whole
      end

      # A message that is one ICU plural of count, the only kind the report's texts have.
      def plural(message, count)
        forms = message.delete_prefix("{count, plural, ").scan(/(\w+) \{([^{}]*)\}/).to_h
        forms.fetch(form.(count), forms["other"]).gsub("#") { number(count) }
      end
    end

    OTHER = ->(_) { "other" }
    RUSSIAN = lambda do |n|
      if n % 10 == 1 && n % 100 != 11 then "one"
      elsif (2..4).cover?(n % 10) && !(12..14).cover?(n % 100) then "few"
      else "many"
      end
    end

    LANGUAGES = {
      "ja" => Language.new(",", ".", "%<m>s月%<d>s日(%<w>s)", "%<m>s/%<d>s", nil, %w[月 火 水 木 金 土 日], OTHER),
      "en" => Language.new(",", ".", "%<w>s, %<month>s %<d>s", "%<m>s/%<d>s",
                           %w[January February March April May June July August September October November December],
                           %w[Mon Tue Wed Thu Fri Sat Sun], ->(n) { n == 1 ? "one" : "other" }),
      "zh-CN" => Language.new(",", ".", "%<m>s月%<d>s日%<w>s", "%<m>s/%<d>s", nil, %w[周一 周二 周三 周四 周五 周六 周日], OTHER),
      "zh-TW" => Language.new(",", ".", "%<m>s月%<d>s日%<w>s", "%<m>s/%<d>s", nil, %w[週一 週二 週三 週四 週五 週六 週日], OTHER),
      "ru" => Language.new("\u00a0", ",", "%<w>s, %<d>s %<month>s", "%<dd>s.%<mm>s",
                           %w[января февраля марта апреля мая июня июля августа сентября октября ноября декабря],
                           %w[пн вт ср чт пт сб вс], RUSSIAN),
      # "many", for a million, reads "other" in the messages, which have no text of its own.
      "fr" => Language.new("\u202f", ",", "%<w>s %<d>s %<month>s", "%<dd>s/%<mm>s",
                           %w[janvier février mars avril mai juin juillet août septembre octobre novembre décembre],
                           %w[lun. mar. mer. jeu. ven. sam. dim.], ->(n) { n < 2 ? "one" : "other" }),
    }.freeze

    # The pages the mail leads to: where to practise, the page that stops the mails, and the URL a mail program asks itself.
    Links = Struct.new(:home, :stop, :one_click)

    # What both forms of the mail say, already in the reader's language: stats are [label, value, [[number, unit], ...],
    # note], days [name, minutes, text] and sections [heading, [[name, count], ...]].
    Content = Struct.new(:subject, :title, :range, :stats, :by_day, :days, :sections, :practise, :reason, :stop, keyword_init: true)

    # The colors of the app's light theme, as the hex values mail programs understand.
    BLUE, INK, MUTED, LINE, PAGE = %w[#1f62b5 #171717 #6b6b6b #e5e5e5 #f5f5f5].freeze
    BAR_HEIGHT = 72
    FONTS = {
      "ja" => "'Hiragino Sans','Yu Gothic UI',Meiryo,", "zh-CN" => "'PingFang SC','Microsoft YaHei',", "zh-TW" => "'PingFang TC','Microsoft JhengHei',",
    }.freeze
    ESCAPES = { "&" => "&amp;", "<" => "&lt;", ">" => "&gt;", '"' => "&quot;", "'" => "&#39;" }.freeze

    module_function

    # weeklyReportMail: the mail of report in locale. Names and words come from the reader's lists, so all text of the HTML is
    # escaped.
    def build(report, locale, links)
      locale = Mail.known_locale(locale)
      content = content_of(report, locale)
      # RFC 8058: the mail program's own "unsubscribe" posts to this URL, without the reader opening a page.
      headers = { "List-Unsubscribe" => "<#{links.one_click}>", "List-Unsubscribe-Post" => "List-Unsubscribe=One-Click" }
      Mail.new(content.subject, text_of(content, links), html_of(content, locale, links), headers)
    end

    # Math.round.
    def round(value) = (value + 0.5).floor

    # Puts values into a message's {name}s.
    def fill(message, values) = message.gsub(/\{(\w+)\}/) { values.fetch($1.to_sym).to_s }

    def one_line(text) = text.gsub(/#{Js::SPACE}+/o, " ").gsub(/\A +| +\z/, "")

    # durationParts of src/lib/dashboard.ts: seconds as one or two numbers with their units.
    def duration_parts(seconds)
      total = round(seconds)
      return [[total, "seconds"]] if total < 60
      return [[total / 60, "minutes"], [total % 60, "seconds"]] if total < 3600

      [[total / 3600, "hours"], [total % 3600 / 60, "minutes"]]
    end

    def content_of(report, locale)
      texts, formats, language = Mail.texts(locale, "weeklyReport"), Mail.texts(locale, "format"), LANGUAGES.fetch(locale)
      t = ->(key, **values) { fill(texts.fetch(key), values) }
      counted = ->(key) { ->(count) { language.plural(texts.fetch(key), count) } }
      runs, day_count = counted.("runs"), counted.("dayCount")
      signed = ->(value, show) { "#{value.positive? ? "+" : value.negative? ? "-" : "±"}#{show.(value.abs)}" }
      duration_of = ->(seconds) { duration_parts(seconds).map { |value, unit| [value.to_s, formats["units"].fetch(unit)] } }
      duration = lambda do |seconds|
        (first, unit), (second, second_unit) = duration_of.(seconds)
        next fill(formats["time"]["one"], value: first, unit: unit) if second.nil? || second == "0"

        fill(formats["time"]["two"], first: first, firstUnit: unit, second: second, secondUnit: second_unit)
      end
      accuracy = ->(value) { language.number(round(value * 10).fdiv(10)) }
      previous, last = report.previous, report.week + 6
      Content.new(
        subject: t.("subject", start: language.date(language.short, report.week), end: language.date(language.short, last)),
        title: t.("title"),
        range: t.("range", start: language.date(language.long, report.week), end: language.date(language.long, last)),
        stats: [
          [t.("count"), runs.(report.count), [[language.number(report.count), counted.("countUnit").(report.count)]],
           previous ? t.("change", value: signed.(report.count - previous.count, runs)) : ""],
          [t.("time"), duration.(report.seconds), duration_of.(report.seconds),
           previous ? t.("change", value: signed.(round(report.seconds) - round(previous.seconds), duration)) : ""],
          [t.("days"), day_count.(report.days), [[language.number(report.days), counted.("daysUnit").(report.days)]],
           previous ? t.("before", value: day_count.(previous.days)) : ""],
          [t.("accuracy"), report.accuracy ? "#{accuracy.(report.accuracy)}%" : "―", [report.accuracy ? [accuracy.(report.accuracy), "%"] : ["―", ""]],
           previous&.accuracy ? t.("before", value: "#{accuracy.(previous.accuracy)}%") : ""],
        ],
        by_day: t.("byDay"),
        days: report.day_seconds.each_with_index.map do |seconds, n|
          # A day with any practice shows at least a minute.
          minutes = seconds.positive? ? [1, round(seconds / 60.0)].max : 0
          [language.weekday(report.week + n), minutes, fill(formats["time"]["one"], value: language.number(minutes), unit: formats["units"]["minutes"])]
        end,
        sections: [
          [t.("lists"), report.lists.map { |name, count| [one_line(name), runs.(count)] }],
          [t.("words"), report.words.map { |text, count| [one_line(text), counted.("mistakes").(count)] }],
        ].reject { |_, rows| rows.empty? },
        practise: t.("practise"), reason: t.("reason"), stop: t.("stop"),
      )
    end

    def text_of(content, links)
      parts = [
        "#{content.title}\n#{content.range}",
        content.stats.map { |label, value, _, note| "#{label}: #{value}#{" (#{note})" unless note.empty?}" }.join("\n"),
        "#{content.by_day}\n#{content.days.map { |name, _, text| "#{name}: #{text}" }.join("\n")}",
        *content.sections.map { |heading, rows| "#{heading}\n#{rows.map { |name, count| "- #{name}: #{count}" }.join("\n")}" },
        "#{content.practise}: #{links.home}",
        "#{content.reason}\n#{content.stop}: #{links.stop}",
      ]
      "#{parts.join("\n\n")}\n"
    end

    def escape(text) = text.gsub(/[&<>"']/, ESCAPES)

    def table(style, rows) = %(<table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="#{style}">#{rows}</table>)

    def heading(text, font) = %(<h2 style="margin:28px 0 6px;#{font};font-size:16px;font-weight:700;color:#{INK}">#{escape(text)}</h2>)

    def html_of(content, locale, links)
      font = "font-family:-apple-system,'Segoe UI',#{FONTS[locale]}sans-serif"
      stats = content.stats.map { |stat| stat_cell(*stat, font) }
      card = [
        %(<div style="#{font};font-size:15px;font-weight:700;color:#{BLUE}">Typle</div>),
        %(<h1 style="margin:8px 0 2px;#{font};font-size:22px;color:#{INK}">#{escape(content.title)}</h1>),
        %(<div style="margin-bottom:16px;#{font};font-size:14px;color:#{MUTED}">#{escape(content.range)}</div>),
        table("", "<tr>#{stats[0, 2].join}</tr><tr>#{stats[2, 2].join}</tr>"),
        heading(content.by_day, font),
        table("table-layout:fixed", bars(content.days, font)),
        *content.sections.map { |title, rows| heading(title, font) + table("", section_rows(rows, font)) },
        %(<table role="presentation" align="center" cellpadding="0" cellspacing="0" style="margin:28px auto 4px"><tr><td style="background:#{BLUE};border-radius:10px">) +
          %(<a href="#{escape(links.home)}" style="display:inline-block;padding:13px 28px;#{font};font-size:15px;font-weight:700;color:#ffffff;text-decoration:none">#{escape(content.practise)}</a></td></tr></table>),
      ]
      inner = table("max-width:560px;background:#ffffff;border-radius:16px", %(<tr><td align="left" style="padding:28px 24px">\n#{card.join("\n")}\n</td></tr>))
      foot = %(<div style="max-width:560px;padding:16px 12px;#{font};font-size:12px;line-height:20px;color:#{MUTED}">#{escape(content.reason)}) +
             %(<br><a href="#{escape(links.stop)}" style="color:#{MUTED}">#{escape(content.stop)}</a></div>)
      <<~HTML
        <!DOCTYPE html>
        <html lang="#{locale}">
        <head><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>#{escape(content.subject)}</title></head>
        <body style="margin:0;padding:0;background:#{PAGE}">
        #{table("background:#{PAGE}", %(<tr><td align="center" style="padding:24px 12px">\n#{inner}\n#{foot}\n</td></tr>))}
        </body>
        </html>
      HTML
    end

    def stat_cell(label, _, parts, note, font)
      numbers = parts.map { |value, unit| %(#{escape(value)}<span style="font-size:14px;font-weight:400"> #{escape(unit)}</span>) }.join(" ")
      box = %(<tr><td style="padding:14px 16px;#{font}"><div style="font-size:13px;color:#{MUTED}">#{escape(label)}</div>) +
            %(<div style="font-size:26px;font-weight:700;color:#{INK};line-height:36px">#{numbers}</div>) +
            %(<div style="font-size:13px;color:#{MUTED}">#{note.empty? ? "&nbsp;" : escape(note)}</div></td></tr>)
      %(<td width="50%" valign="top" style="padding:6px">#{table("border:1px solid #{LINE};border-radius:12px", box)}</td>)
    end

    def bars(days, font)
      most = days.map { |_, minutes, _| minutes }.max
      columns = days.map do |_, minutes, text|
        practised = minutes.positive?
        height = practised ? [4, round(minutes.fdiv(most) * BAR_HEIGHT)].max : 2
        %(<td align="center" valign="bottom" style="padding:0 4px;#{font};font-size:12px;color:#{MUTED}"><div style="line-height:18px">#{escape(text) if practised}</div>) +
          %(<div style="height:#{height}px;width:100%;max-width:44px;background:#{practised ? BLUE : LINE};border-radius:4px 4px 0 0;font-size:0;line-height:0">&nbsp;</div></td>)
      end
      names = days.map { |name, _| %(<td align="center" style="border-top:1px solid #{LINE};padding-top:6px;#{font};font-size:12px;color:#{MUTED}">#{escape(name)}</td>) }
      "<tr>#{columns.join}</tr><tr>#{names.join}</tr>"
    end

    def section_rows(rows, font)
      rows.each_with_index.map do |(name, count), n|
        border = n < rows.size - 1 ? "border-bottom:1px solid #{LINE};" : ""
        %(<tr><td style="padding:10px 0;#{border}#{font};font-size:15px;color:#{INK};word-break:break-word;overflow-wrap:anywhere">#{escape(name)}</td>) +
          %(<td align="right" style="padding:10px 0 10px 12px;#{border}#{font};font-size:14px;color:#{MUTED};white-space:nowrap">#{escape(count)}</td></tr>)
      end.join
    end
  end
end
