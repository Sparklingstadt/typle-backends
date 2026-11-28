module Typle
  # JSON values (as Typle::AuthBody parses them) as a JavaScript object holds them once JSON.parse has read them: the
  # members of an object in JavaScript's own order (the keys that are array indexes first, ascending, then the others in
  # the order they were first written; a repeated key keeps its first place and its last value, as a Ruby Hash does), and
  # the text JSON.stringify writes of a value. The login start needs both for additionalParams and additionalData
  # (jsEntries and jsSpread of server/internal/web/auth_body.go, which keep the members' JSON as it was written).
  module JsObject
    # The largest array index (2^32 - 2): a key that is one is ordered as a number.
    MAX_INDEX = 4_294_967_294

    module_function

    # The members of an object, [[key, value], ...], in JavaScript's order.
    def entries(object)
      indexes, names = object.to_a.partition { |key, _| index?(key) }
      indexes.sort_by { |key, _| key.to_i } + names
    end

    # Whether key is an array index: a canonical whole number from 0 to 2^32 - 2.
    def index?(key) = key.match?(/\A(?:0|[1-9][0-9]*)\z/) && key.to_i <= MAX_INDEX

    # The members {...value} spreads: an object's, an array's elements under their indexes, a string's UTF-16 code units
    # under theirs, and none of a number, a boolean or null. A code unit of a surrogate pair stands alone in JavaScript;
    # here it is U+FFFD, which is what URLSearchParams writes of one (the only place the spread of a string goes).
    def spread(value)
      case value
      when Hash then entries(value)
      when Array then value.each_with_index.map { |item, i| [i.to_s, item] }
      when String
        units = value.each_char.flat_map { |char| char.ord > 0xFFFF ? ["\u{FFFD}", "\u{FFFD}"] : [char] }
        units.each_with_index.map { |unit, i| [i.to_s, unit] }
      else []
      end
    end

    # JSON.stringify(value) of a value JSON.parse gave: the members of an object in JavaScript's order, a number as
    # Number#toString writes it (an integer past 2^53 rounded to the double JSON.parse makes of it, a number that does not
    # fit a double null), and strings as JSON.stringify escapes them (CookieCache.js_string).
    def stringify(value)
      case value
      when Hash then "{#{entries(value).map { |key, item| "#{CookieCache.js_string(key)}:#{stringify(item)}" }.join(",")}}"
      when Array then "[#{value.map { |item| stringify(item) }.join(",")}]"
      when String then CookieCache.js_string(value)
      when Integer then value.abs > Js::MAX_SAFE ? stringify(value.to_f) : value.to_s
      when Float then value.finite? ? Js.number(value) : "null"
      when true then "true"
      when false then "false"
      else "null"
      end
    end
  end
end
