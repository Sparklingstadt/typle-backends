module Typle
  # Better Auth's cookies with their attributes, as getCookies of better-auth/dist/cookies/index.mjs makes them for
  # typle-r's settings (src/server/betterAuth.ts; server/internal/session/cookies.go): Path=/, HttpOnly, SameSite=Lax,
  # and Secure with the __Secure- prefix when AUTH_URL is HTTPS. max_age is nil for a cookie of the browser's session.
  module AuthCookies
    Cookie = Struct.new(:name, :path, :max_age, :http_only, :secure, :same_site, keyword_init: true)

    # typle-r's session.expiresIn (MONTH_SECONDS): a login lasts 30 days, and so does its cookie.
    SESSION_SECONDS = 30 * 24 * 60 * 60

    # The cookie that makes the next Sparklingstadt ID login ask for the password (SID_RELOGIN_COOKIE of
    # src/server/sidLogin.ts): without the __Secure- prefix, unsigned, lasting 30 days (server/internal/auth/relogin.go).
    RELOGIN = "typle-sid-relogin".freeze

    module_function

    # The relogin cookie, lasting max_age seconds.
    def relogin(secure, max_age = SESSION_SECONDS)
      Cookie.new(name: RELOGIN, path: "/", max_age: max_age, http_only: true, secure: secure, same_site: "Lax")
    end

    # The Set-Cookie value the sign-out hook of sidRelogin sets: typle-sid-relogin=1 for 30 days.
    def relogin_set_cookie(secure) = set_cookie(relogin(secure), "1")

    # The Set-Cookie value that removes it (Max-Age=0), as the Sparklingstadt ID callback hook of sidRelogin sets it.
    def relogin_expire(secure) = set_cookie(relogin(secure, 0), "")

    # Whether a Cookie header carries the relogin cookie, whatever its value (hasReloginCookie of src/server/sidLogin.ts).
    def relogin?(header) = Js.header(header.to_s).split(";").any? { |part| Js.trim(part).start_with?("#{RELOGIN}=") }

    # Better Auth's session_token cookie (30 days), its session_data cookie (the cookie cache, cache_seconds:
    # session.cookieCache.maxAge, COOKIE_CACHE_SECONDS) and its dont_remember cookie (no Max-Age).
    def cookies(secure, cache_seconds)
      prefix = secure ? "__Secure-" : ""
      cookie = lambda do |name, max_age|
        Cookie.new(name: "#{prefix}better-auth.#{name}", path: "/", max_age: max_age, http_only: true, secure: secure, same_site: "Lax")
      end
      [cookie.("session_token", SESSION_SECONDS), cookie.("session_data", cache_seconds), cookie.("dont_remember", nil)]
    end

    # The Set-Cookie value that sets cookie to value, as better-call's serializeCookieValue writes it: Max-Age, Path,
    # HttpOnly, Secure, SameSite in that order. value is written as it is: it must already be what the cookie carries
    # (Sessions.sign's value, or a session_data value, which is base64url and so the same once encodeURIComponent has
    # seen it).
    def set_cookie(cookie, value) = serialize(cookie, value, cookie.max_age)

    # The Set-Cookie value that removes cookie, as expireCookie writes it: empty, with Max-Age=0 and its attributes.
    def expire(cookie) = serialize(cookie, "", 0)

    def serialize(cookie, value, max_age)
      text = +"#{cookie.name}=#{value}"
      text << "; Max-Age=#{max_age}" if max_age && max_age >= 0
      text << "; Path=#{cookie.path}" unless cookie.path.to_s.empty?
      text << "; HttpOnly" if cookie.http_only
      text << "; Secure" if cookie.secure
      text << "; SameSite=#{cookie.same_site}" unless cookie.same_site.to_s.empty?
      text
    end
  end
end
