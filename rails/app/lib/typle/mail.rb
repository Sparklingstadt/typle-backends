module Typle
  # The mails of typle-r (server/internal/mail/mail.go): those of the email login (src/server/mail.ts) and the weekly report
  # (Typle::WeeklyMail), in the reader's language, sent with Resend. html, when there is one, is what mail programs show
  # instead of text; headers are added to the mail's own.
  Mail = Struct.new(:subject, :text, :html, :headers) do
    class << self
      # The language the screen of a request is shown in, read from its Cookie header (mailLocale).
      def locale_of(cookies)
        cookies.to_s.split(";").each do |part|
          name, value = Js.trim(part).split("=", -1)
          return value if name == "NEXT_LOCALE" && Mail::LOCALES.include?(value)
        end
        Mail::DEFAULT_LOCALE
      end

      def known_locale(locale) = Mail::LOCALES.include?(locale) ? locale : Mail::DEFAULT_LOCALE

      # A file of the texts of a language: src/messages/<locale>/<name>.json of typle-r.
      def texts(locale, name)
        Mail::TEXTS.compute_if_absent([locale, name]) { Catalog.read("src/messages/#{locale}/#{name}.json").freeze }
      end

      # verifyMail: the mail that asks to confirm the address with link.
      def verify(locale, link) = written("verify", locale, link)

      # resetMail: the mail with the link that sets a new password.
      def reset(locale, link) = written("reset", locale, link)

      # registeredMail: the mail to an address signed up again though it has an account; link is the sign-in page.
      def registered(locale, link) = written("registered", locale, link)

      private

      def written(kind, locale, link)
        subject, body = texts(known_locale(locale), "mail")[kind].values_at("subject", "body")
        new(subject, body.sub("{link}") { link })
      end
    end
  end

  # The languages of the app (src/i18n/config.ts), and the one of a reader whose own is not known.
  Mail::LOCALES = %w[ja en zh-CN zh-TW ru fr].freeze
  Mail::DEFAULT_LOCALE = "ja".freeze
  Mail::TEXTS = Concurrent::Map.new
end
