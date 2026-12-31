package typle.mail

import typle.lib.JsObject
import typle.lib.JsonWriter
import typle.lib.Resources
import typle.lib.jsArray
import typle.lib.jsObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

// server/internal/mail/mail.go: the mails of typle-r, those of the email login (src/server/mail.ts) and the weekly report
// (WeeklyMail.kt), in the reader's language, sent with Resend.

/** The languages of the app (src/i18n/config.ts), and the one of a reader whose own is not known. */
object Locales {
    const val DEFAULT = "ja"
    val all = listOf("ja", "en", "zh-CN", "zh-TW", "ru", "fr")

    fun known(locale: String) = if (locale in all) locale else DEFAULT

    /** mailLocale: the language the screen of a request is shown in, read from its Cookie header. */
    fun of(cookies: String?): String = (cookies ?: "").split(';').map { it.trim().split('=') }
        .firstOrNull { it[0] == "NEXT_LOCALE" && it.getOrNull(1) in all }?.get(1) ?: DEFAULT
}

/** The texts of a language: src/messages/<locale>/{mail,weeklyReport,format}.json of typle-r. */
internal class Texts(locale: String) {
    val mail = Resources.json("messages/$locale/mail.json")
    val report = Resources.json("messages/$locale/weeklyReport.json")
    private val format = Resources.json("messages/$locale/format.json")
    val time = format["time"] as JsObject
    val units = format["units"] as JsObject

    companion object {
        private val all by lazy { Locales.all.associateWith(::Texts) }
        fun of(locale: String) = all.getValue(Locales.known(locale))
    }
}

/** A mail to send. html, when there is one, is what mail programs show instead of text; headers are added to the mail's own. */
data class Mail(val subject: String, val text: String, val html: String? = null, val headers: Map<String, String>? = null) {
    companion object {
        private fun written(kind: String, locale: String, link: String): Mail {
            val text = Texts.of(locale).mail[kind] as JsObject
            return Mail(text["subject"] as String, (text["body"] as String).replaceFirst("{link}", link))
        }

        /** verifyMail: the mail that asks to confirm the address with link. */
        fun verify(locale: String, link: String) = written("verify", locale, link)

        /** resetMail: the mail with the link that sets a new password. */
        fun reset(locale: String, link: String) = written("reset", locale, link)

        /** registeredMail: the mail to an address signed up again though it has an account; link is the sign-in page. */
        fun registered(locale: String, link: String) = written("registered", locale, link)
    }
}

/** MailRefused: Resend answered that it did not take the mail, so it was not sent. Any other failure leaves that open. */
class MailRefused(val status: Int) : Exception("mail was not sent: Resend answered $status")

/**
 * Sends mails with Resend: key is RESEND_API_KEY, from is TYPLE_MAIL_FROM and url is TYPLE_RESEND_URL, which replaces the
 * endpoint in the tests. scope is TYPLE_MAIL_CAP_SCOPE, which keeps the tests' count of the day's mails apart.
 */
class Mailer(private val key: String, private val from: String, url: String = "", val scope: String = "") {
    private val url = url.ifEmpty { "https://api.resend.com/emails" }

    companion object {
        private val client: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).version(HttpClient.Version.HTTP_1_1).build() }

        /** Null unless RESEND_API_KEY and TYPLE_MAIL_FROM are both set (emailLoginConfigured of src/lib/emailLogin.ts). */
        fun fromEnv(env: Map<String, String>): Mailer? {
            fun get(name: String) = env[name] ?: ""
            if (get("RESEND_API_KEY").isEmpty() || get("TYPLE_MAIL_FROM").isEmpty()) return null
            return Mailer(get("RESEND_API_KEY"), get("TYPLE_MAIL_FROM"), get("TYPLE_RESEND_URL"), get("TYPLE_MAIL_CAP_SCOPE"))
        }
    }

    /** sendMail. Its errors tell neither the address nor a link's token. */
    fun send(to: String, mail: Mail) {
        val body = JsObject().apply {
            put("from", from)
            put("to", jsArray(listOf(to)))
            put("subject", mail.subject)
            put("text", mail.text)
            mail.html?.let { put("html", it) }
            mail.headers?.let { headers -> put("headers", jsObject(*headers.toList().toTypedArray())) }
        }
        val request = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JsonWriter.stringify(body))).build()
        val status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        if (status !in 200..299) throw MailRefused(status)
    }
}
