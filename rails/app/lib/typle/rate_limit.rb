module Typle
  # Better Auth's rate limiter with the in-memory storage (better-auth/dist/api/rate-limiter/index.mjs), with typle-r's
  # customRules (src/server/betterAuth.ts; server/internal/auth/ratelimit.go). It counts per client address and path;
  # the rules are the default, then the first of getDefaultSpecialRules that matches, then typle-r's custom rule of the
  # exact path. Puma serves requests on several threads, so the entries are kept under a Mutex.
  class RateLimit
    Rule = Struct.new(:window, :max)

    # MEMORY_STORE_MAX_ENTRIES: past it the ended entries go, then the oldest made.
    MAX_ENTRIES = 100_000
    # The address of the shared bucket a path has when no client address could be read (NO_TRUSTED_IP_KEY).
    NO_TRUSTED_IP = "no-trusted-ip".freeze
    BASE = "/api/auth".freeze

    # The rule of a path (below /api/auth, as normalize_path gives it): 100 requests in 10 s, Better Auth's special
    # rules, then typle-r's customRules.
    def self.rule_for(path)
      rule = Rule.new(10, 100)
      if path.start_with?("/sign-in", "/sign-up", "/change-password", "/change-email")
        rule = Rule.new(10, 3)
      elsif %w[/request-password-reset /send-verification-email /email-otp/send-verification-otp /email-otp/request-password-reset].include?(path) ||
            path.start_with?("/forget-password")
        rule = Rule.new(60, 3)
      end
      case path
      when "/sign-in/social" then Rule.new(60, 100)
      when "/sign-in/demo" then Rule.new(60, 20)
      when "/get-session" then Rule.new(10, 1000)
      # Only a ceiling: the email login has limits of its own in the database (Typle::EmailLogin).
      when "/sign-in/email", "/sign-up/email", "/send-verification-email", "/confirm-email", "/request-password-reset", "/reset-password",
           "/change-password" then Rule.new(60, 30)
      else rule
      end
    end

    # normalizePathname of @better-auth/core/dist/utils/url.mjs: the request's path below /api/auth, without trailing
    # slashes, "/" for the base itself.
    def self.normalize_path(path)
      path = path.sub(%r{/+\z}, "")
      path = "/" if path.empty?
      return "/" if path == BASE
      return path unless path.start_with?("#{BASE}/")

      below = path.delete_prefix(BASE).sub(%r{/+\z}, "")
      below.empty? ? "/" : below
    end

    # ipv4 of zod's regexes, as isIPv4 checks an address.
    IPV4 = /\A(?:(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])\.){3}(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9][0-9]|[0-9])\z/
    # isValidIPv6 of zod: only hex digits, colons and dots, then an address the URL parser reads as an IPv6 host.
    IPV6_ALPHABET = /\A[0-9a-fA-F:.]+\z/

    # The address getIP of @better-auth/core/dist/utils/ip.mjs reads from an X-Forwarded-For value (getIPFromHeader)
    # when no trusted proxy is set: only a value of one valid address is trusted (a chain may be forged at its left),
    # written as normalizeIP writes it. nil when there is none (also for no header).
    def self.client_ip(forwarded_for)
      return nil if forwarded_for.nil?

      ips = forwarded_for.split(",").map { |ip| Js.trim(ip) }.reject(&:empty?)
      return nil unless ips.size == 1 && (ipv4?(ips[0]) || ipv6?(ips[0]))

      normalize_ip(ips[0])
    end

    def self.ipv4?(text) = IPV4.match?(text)

    def self.ipv6?(text) = IPV6_ALPHABET.match?(text) && !ipv6_pieces(text).nil?

    # The IPv6 parser of the URL Standard (what new URL("http://[...]") runs): the eight pieces, or nil for no address.
    def self.ipv6_pieces(text)
      chars = text.chars
      address = Array.new(8, 0)
      piece = 0
      compress = nil
      at = 0
      if chars[at] == ":"
        return nil unless chars[at + 1] == ":"

        at += 2
        piece += 1
        compress = piece
      end
      while at < chars.size
        return nil if piece == 8

        if chars[at] == ":"
          return nil unless compress.nil?

          at += 1
          piece += 1
          compress = piece
          next
        end
        value = length = 0
        while length < 4 && chars[at]&.match?(/\h/)
          value = (value * 16) + chars[at].to_i(16)
          at += 1
          length += 1
        end
        if chars[at] == "."
          return nil if length.zero? || piece > 6

          at -= length
          seen = 0
          while at < chars.size
            part = nil
            if seen.positive?
              return nil unless chars[at] == "." && seen < 4

              at += 1
            end
            return nil unless chars[at]&.match?(/[0-9]/)

            while chars[at]&.match?(/[0-9]/)
              return nil if part&.zero?

              part = ((part || 0) * 10) + chars[at].to_i
              return nil if part > 255

              at += 1
            end
            address[piece] = (address[piece] * 0x100) + part
            seen += 1
            piece += 1 if seen == 2 || seen == 4
          end
          return nil unless seen == 4

          break
        elsif chars[at] == ":"
          at += 1
          return nil if at >= chars.size
        elsif at < chars.size
          return nil
        end
        address[piece] = value
        piece += 1
      end
      if compress
        swaps = piece - compress
        piece = 7
        while piece != 0 && swaps.positive?
          address[piece], address[compress + swaps - 1] = address[compress + swaps - 1], address[piece]
          piece -= 1
          swaps -= 1
        end
      elsif piece != 8
        return nil
      end
      address
    end

    # normalizeIP with the default ipv6Subnet of 64: an IPv4 address as it is, an IPv4-mapped IPv6 address as its IPv4
    # address (extractIPv4FromMapped), any other IPv6 address in full, lowercase, to its /64.
    def self.normalize_ip(ip)
      return ip.downcase if ipv4?(ip)

      mapped = mapped_ipv4(ip)
      return mapped.downcase if mapped

      groups = expand_ipv6(ip)
      groups.each_with_index.map { |group, n| n < 4 ? group : "0000" }.join(":").downcase
    end

    # extractIPv4FromMapped, its three ways in order.
    def self.mapped_ipv4(ipv6)
      lower = ipv6.downcase
      return lower[7..] if lower.start_with?("::ffff:") && ipv4?(lower[7..])

      parts = ipv6.split(":", -1)
      return parts[6] if parts.size == 7 && parts[5].downcase == "ffff" && ipv4?(parts[6])

      return nil unless lower.include?("::ffff:") || lower.include?(":ffff:")

      groups = expand_ipv6(ipv6)
      return nil unless groups.size == 8 && groups[0, 5].all?("0000") && groups[5] == "ffff" && !groups[6].empty? && !groups[7].empty?

      [groups[6][0, 2], groups[6][2, 2], groups[7][0, 2], groups[7][2, 2]].map { |hex| hex.to_i(16) }.join(".")
    end

    # expandIPv6 (after replaceDottedIPv4Tail): the eight groups, each padded to four digits, in their case.
    def self.expand_ipv6(input)
      tail_at = input.rindex(":") + 1
      tail = input[tail_at..]
      if ipv4?(tail)
        a, b, c, d = tail.split(".").map(&:to_i)
        input = "#{input[0, tail_at]}#{((a << 8) | b).to_s(16)}:#{((c << 8) | d).to_s(16)}"
      end
      pad = ->(groups) { groups.map { |group| group.rjust(4, "0") } }
      return pad.(input.split(":", -1)) unless input.include?("::")

      left, right = input.split("::", -1)
      left = left.to_s.empty? ? [] : left.split(":", -1)
      right = right.to_s.empty? ? [] : right.split(":", -1)
      pad.(left) + Array.new(8 - left.size - right.size, "0000") + pad.(right)
    end

    def initialize(max_entries: MAX_ENTRIES)
      @max_entries = max_entries
      @mutex = Mutex.new
      # "<ip>|<path>" => [count, lastRequest in ms, window in ms], in the order they were made.
      @entries = {}
    end

    # Counts a request of ip (client_ip; nil or "" when there is none) to path (normalize_path) at now, and answers
    # [whether it may go on, the seconds to wait when it may not, as X-Retry-After says]. As in decideConsume, each
    # allowed request moves the window's start to now, a refused one does not.
    def allow(path, ip, now = Time.now)
      ip = NO_TRUSTED_IP if ip.nil? || ip.empty?
      key = "#{ip}|#{path}"
      rule = self.class.rule_for(path)
      window = rule.window * 1000
      at = CookieCache.millis(now)
      @mutex.synchronize do
        prune(at)
        count, last = @entries[key]
        if count.nil? || at - last >= window
          # The memory store holds an ended entry no more: it is made again, last.
          @entries.delete(key)
          @entries[key] = [1, at, window]
          return [true, nil]
        end
        return [false, (last + window - at).fdiv(1000).ceil] if count >= rule.max

        @entries[key] = [count + 1, at, window]
        [true, nil]
      end
    end

    # The keys counted, oldest made first (for the tests).
    def keys = @mutex.synchronize { @entries.keys }

    def clear = @mutex.synchronize { @entries.clear }

    private

    # pruneMemoryStore: past max_entries the entries whose window is over go, then the oldest made. (An entry whose
    # window is over counts as none, so dropping it only when there are too many changes no answer.)
    def prune(at)
      return if @entries.size <= @max_entries

      @entries.delete_if { |_, (_, last, window)| at - last >= window }
      @entries.shift while @entries.size > @max_entries
    end

    # The limiter of this process, which every /api/auth request goes through (Better Auth's memory map).
    LIMITER = new
  end
end
