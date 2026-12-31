// Package mail writes and sends the mails of typle-r: those of the email login (src/server/mail.ts) and the weekly report
// (src/server/weeklyReportMail.ts), in the reader's language, sent with Resend.
package mail

import (
	"bytes"
	"context"
	"embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

// Locales are the languages of the app (src/i18n/config.ts), DefaultLocale first.
var Locales = []string{"ja", "en", "zh-CN", "zh-TW", "ru", "fr"}

const (
	// DefaultLocale is the language of a reader whose own is not known.
	DefaultLocale = "ja"
	localeCookie  = "NEXT_LOCALE"
)

// KnownLocale is locale when it is one of the app's, and DefaultLocale otherwise.
func KnownLocale(locale string) string {
	for _, known := range Locales {
		if locale == known {
			return locale
		}
	}
	return DefaultLocale
}

// LocaleOf is mailLocale: the language the screen of a request is shown in, read from its Cookie header.
func LocaleOf(cookies string) string {
	for _, part := range strings.Split(cookies, ";") {
		name, value, _ := strings.Cut(strings.TrimSpace(part), "=")
		value, _, _ = strings.Cut(value, "=")
		if name == localeCookie && value != "" && KnownLocale(value) == value {
			return value
		}
	}
	return DefaultLocale
}

// messages is src/messages of typle-r, the files the mails are written from (scripts/sync-from-typle-r.sh copies them;
// TestMessagesMatchTheCopy checks them against src/messages).
//
//go:embed messages
var messages embed.FS

type texts struct {
	mail   map[string]struct{ Subject, Body string }
	report map[string]string
	format struct {
		Units map[string]string
		Time  struct{ One, Two string }
	}
}

var textsOf = func() map[string]*texts {
	all := map[string]*texts{}
	for _, locale := range Locales {
		t := &texts{}
		for name, to := range map[string]any{"mail": &t.mail, "weeklyReport": &t.report, "format": &t.format} {
			data, err := messages.ReadFile("messages/" + locale + "/" + name + ".json")
			if err == nil {
				err = json.Unmarshal(data, to)
			}
			if err != nil {
				panic(err) // The files are part of the program.
			}
		}
		all[locale] = t
	}
	return all
}()

// Mail is a mail to send. HTML, when there is one, is what mail programs show instead of Text; Headers are added to the
// mail's own.
type Mail struct {
	Subject string            `json:"subject"`
	Text    string            `json:"text"`
	HTML    string            `json:"html,omitempty"`
	Headers map[string]string `json:"headers,omitempty"`
}

func written(kind, locale, link string) Mail {
	text := textsOf[KnownLocale(locale)].mail[kind]
	return Mail{Subject: text.Subject, Text: strings.Replace(text.Body, "{link}", link, 1)}
}

// Verify is verifyMail: the mail that asks to confirm the address with link.
func Verify(locale, link string) Mail { return written("verify", locale, link) }

// Reset is resetMail: the mail with the link that sets a new password.
func Reset(locale, link string) Mail { return written("reset", locale, link) }

// Registered is registeredMail: the mail to an address signed up again though it has an account; link is the sign-in page.
func Registered(locale, link string) Mail { return written("registered", locale, link) }

const resendURL = "https://api.resend.com/emails"

// Sender sends mails with Resend: Key is RESEND_API_KEY, From is TYPLE_MAIL_FROM and URL is TYPLE_RESEND_URL, which
// replaces the endpoint in the tests.
type Sender struct{ Key, From, URL string }

// Refused is MailRefused: Resend answered that it did not take the mail, so it was not sent. Any other failure leaves
// that open.
type Refused struct{ Status int }

func (r *Refused) Error() string {
	return fmt.Sprintf("mail was not sent: Resend answered %d", r.Status)
}

var client = &http.Client{Timeout: 10 * time.Second}

// Send is sendMail. Its errors tell neither the address nor a link's token.
func (s Sender) Send(ctx context.Context, to string, m Mail) error {
	var body bytes.Buffer
	encoder := json.NewEncoder(&body)
	encoder.SetEscapeHTML(false)
	if err := encoder.Encode(struct {
		From string   `json:"from"`
		To   []string `json:"to"`
		Mail
	}{s.From, []string{to}, m}); err != nil {
		return errors.New("mail could not be written")
	}
	url := s.URL
	if url == "" {
		url = resendURL
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, url, &body)
	if err != nil {
		return errors.New("the mail service's URL is not one")
	}
	request.Header.Set("Authorization", "Bearer "+s.Key)
	request.Header.Set("Content-Type", "application/json")
	response, err := client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	// Drained so that the connection can be reused.
	_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 1<<20))
	if response.StatusCode < 200 || response.StatusCode > 299 {
		return &Refused{response.StatusCode}
	}
	return nil
}
