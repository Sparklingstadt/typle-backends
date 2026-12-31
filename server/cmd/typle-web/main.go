// Command typle-web serves the Go backend locally: every /api path of typle-r (/api/health, /api/workspace,
// /api/workspace/records, /api/account/signout-everywhere, /api/account/weekly-report, /api/demo/reset,
// /api/weekly-report/send, /api/unsubscribe and the logins under /api/auth), with the
// same handler as the Vercel function api/go.go (server/vercel), but without its TYPLE_BACKEND_COMPARE gate. The E2E
// (e2e/README.md) runs it behind e2e/proxy.cjs. It reads the environment only (vercel.New and web.LoginFromEnv: the
// database's DATABASE_URL or POSTGRES_URL; BETTER_AUTH_SECRET, AUTH_URL, COOKIE_CACHE_SECONDS and NODE_ENV; the logins'
// AUTH_GITHUB_ID and _SECRET, DEMO_LOGIN, LOCAL_DEVELOPMENT_LOGIN and
// LOCAL_DEVELOPMENT_LAN_HOST; the mails' RESEND_API_KEY, TYPLE_MAIL_FROM, TYPLE_RESEND_URL and TYPLE_MAIL_CAP_SCOPE; the
// crons' CRON_SECRET); it does not load .env.local.
package main

import (
	"context"
	"flag"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/sparklingstadt/typle-backends/server/internal/serve"
	"github.com/sparklingstadt/typle-backends/server/vercel"
)

func main() {
	addr := flag.String("addr", "127.0.0.1:8081", "address to listen on")
	flag.Parse()

	backend := vercel.New(false)
	defer backend.Close()

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// A client that sends or reads slowly, or keeps an idle connection open, does not hold it for ever.
	server := &http.Server{Handler: backend, ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout: 30 * time.Second, WriteTimeout: time.Minute, IdleTimeout: 2 * time.Minute}
	listener, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatal(err)
	}
	log.Printf("serving the Go backend on http://%s", *addr)
	// On SIGINT or SIGTERM, requests in flight get 5 seconds to finish before the deferred Close releases the database.
	if err := serve.Serve(ctx, server, listener, 5*time.Second); err != nil {
		log.Fatal(err)
	}
}
