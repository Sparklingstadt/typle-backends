module Typle
  # Sends mails with Resend (sendMail of src/server/mail.ts; server/internal/mail/mail.go). key is RESEND_API_KEY, from is
  # TYPLE_MAIL_FROM, url is TYPLE_RESEND_URL, which replaces the endpoint in the tests, and scope is TYPLE_MAIL_CAP_SCOPE,
  # which keeps the tests' count of the day's mails apart.
  class Mailer
    RESEND_URL = "https://api.resend.com/emails".freeze
    TIMEOUT = 10

    # MailRefused: Resend answered that it did not take the mail, so it was not sent. Any other failure leaves that open.
    class Refused < StandardError
      attr_reader :status

      def initialize(status)
        super("mail was not sent: Resend answered #{status}")
        @status = status
      end
    end

    # The mails of a login being sent beside their answers.
    THREADS = Concurrent::CachedThreadPool.new

    attr_reader :scope

    # nil unless RESEND_API_KEY and TYPLE_MAIL_FROM are both set (emailLoginConfigured of src/lib/emailLogin.ts).
    def self.read(env)
      key, from = env.values_at("RESEND_API_KEY", "TYPLE_MAIL_FROM").map(&:to_s)
      new(key: key, from: from, url: env["TYPLE_RESEND_URL"].to_s, scope: env["TYPLE_MAIL_CAP_SCOPE"].to_s) unless key.empty? || from.empty?
    end

    # Runs the sending of a login's mail beside the answer, so that neither its time nor a failure tells whether an address
    # has an account.
    def self.beside(&work)
      THREADS.post { Rails.application.executor.wrap(&work) }
    end

    def initialize(key:, from:, url: "", scope: "")
      @key = key
      @from = from
      @url = url.empty? ? RESEND_URL : url
      @scope = scope
    end

    # Raises Refused when Resend does not take the mail. The errors tell neither the address nor a link's token.
    def deliver(to, mail)
      body = { "from" => @from, "to" => [to], "subject" => mail.subject, "text" => mail.text, "html" => mail.html, "headers" => mail.headers }.compact
      answer = ProviderHttp.request("POST", @url, timeout: TIMEOUT, body: JSON.generate(body),
                                    headers: { "Authorization" => "Bearer #{@key}", "Content-Type" => "application/json" })
      raise Refused, answer.status unless answer.success?
    end
  end
end
