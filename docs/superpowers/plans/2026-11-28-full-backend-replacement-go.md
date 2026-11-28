# 完全な置き換え（1）：E2E の仕組みと Go の実装 計画

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** typle-r の画面（`next start`）の `/api/*` を Go の実装だけに答えさせ、typle-r の Playwright の E2E を全部通す。

**Architecture:** 新しい `e2e/` に Node のプロキシと Playwright の設定を置く。`/api/*` は選んだ実装へ、それ以外は Next.js へ送る。Go は `server/internal/web` の経路表に、`/api/auth/*`・`/api/account/signout-everywhere`・`/api/demo/reset` を足す。Better Auth と同じ Cookie と表の形で読み書きするので、同じ DB と secret の Next.js と行き来してもログインが切れない。

**Tech Stack:** Go 1.x（今の `go.mod`）、pgx v5、標準ライブラリーの `crypto/ecdsa`・`crypto/rsa`。Node 22 のプロキシ（標準ライブラリーだけ）。typle-r の `@playwright/test`。

**Spec:** `docs/superpowers/specs/2026-11-28-full-backend-replacement-design.md`

この計画は設計書の「進め方」の 1・2 です。Kotlin・Rails・Laravel は、Task 9 の覚え書きができてから別の計画にします。

## Global Constraints

- 合わせる typle-r は v2.68.2（`origin/main` の `400c716a`）、Better Auth は 1.7.28。細部は typle-r の `node_modules/better-auth/dist` と `node_modules/@better-auth/core/dist` のソースを正とする。
- 経路ごとに、typle-r と同じ状態コード・同じ JSON の値・同じ Cookie（名前・属性）・同じ DB の結果で答える。バイト列はそろえなくてよい。
- typle-r のファイルは1つも変えない。E2E は typle-r のチェックアウトから直接読む。
- `/api/*` のすべての答えに、今の `securityHeaders` の5つを付ける（`/api/auth/*` も）。
- 開けていない `/api/auth/*` は `404 {"error":"notFound"}`。開けるのは `GET /get-session`・`POST /sign-out`・`POST /sign-in/social`・`GET /callback/github`・`GET /callback/sid`。加えて、`POST /sign-in/local` は開発用のログインが有効なときだけ、`POST /sign-in/demo` は `DEMO_LOGIN=1` のときだけ開ける。
- アカウントの行（`typle_auth_accounts`）に、プロバイダーのトークンを残さない（`access_token`・`refresh_token`・`id_token`・`access_token_expires_at`・`refresh_token_expires_at` は NULL）。
- セッションは30日で、延長しない。デモのセッションは2日。Cookie のキャッシュの窓は `COOKIE_CACHE_SECONDS`（1〜300 の整数、それ以外は 300）。
- 環境変数の名前は typle-r と同じ: `AUTH_URL`・`BETTER_AUTH_SECRET`・`DATABASE_URL`（または `POSTGRES_URL`）・`DEMO_LOGIN`・`AUTH_GITHUB_ID`・`AUTH_GITHUB_SECRET`・`AUTH_SID_ISSUER`・`AUTH_SID_ID`・`AUTH_SID_SECRET`・`CRON_SECRET`・`COOKIE_CACHE_SECONDS`・`LOCAL_DEVELOPMENT_LOGIN`・`LOCAL_DEVELOPMENT_LAN_HOST`・`VERCEL`。

## Review Focus

1. **改ざんされた `session_data` Cookie**: 署名が合わない・形が違う・token が `session_token` と違うキャッシュは使わず、DB の行を読む（`get-session` では Cookie を消す）。Task 3 にテストを置く。
2. **よそへ戻そうとする `callbackURL`・`errorCallbackURL`**: AUTH_URL のオリジンの外の絶対 URL は 403 で断る。`/` で始まる相対パスは通し、`//evil.example` は断る。Task 7 にテストを置く。
3. **使い回し・期限切れ・別のブラウザーの `state`**: Better Auth の `parseGenericState` の順（docs/better-auth-contract.md、台帳 Ruling 6）に合わせる。verification を読み、署名付きの `state` Cookie を確かめ、Cookie が通ったあとで行を消す。行がない・Cookie がない／違う・10 分を過ぎた、のどれも `state_mismatch` に戻す。戻り先は state に入っている errorURL があればそこ、なければ `/signin`。Cookie がない／違うときは行を消さない（偽の要求で本物のブラウザーの state を燃やさないため）。Task 8 にテストを置く。
4. **ID トークンの検証漏れ**: 署名・`iss`・`aud`・`exp`・`nonce` のどれかが合わなければ、ユーザーもセッションも作らずに `/signin?error=…` に戻す。Task 8 にテストを置く。
5. **DB が止まっているとき**: `get-session` は 500、`signout-everywhere` は 503 `databaseUnavailable`。どちらも Cookie を消さない。`/api/demo/reset` も 503。Task 4・6 にテストを置く。

---

## ファイルの構成

| ファイル | 役目 |
|---|---|
| `e2e/proxy.cjs`（新規） | 3101 で受け、`/api/` は `TYPLE_E2E_BACKEND_URL` へ、それ以外は `TYPLE_E2E_NEXT_URL` へ送る |
| `e2e/playwright.config.cjs`（新規） | typle-r の `tests/e2e` を走らせる設定。Next.js・偽の Sparklingstadt ID・実装・プロキシを起動する |
| `e2e/backends.cjs`（新規） | 実装の名前から、起動するコマンドとポートを引く表 |
| `e2e/run.sh`（新規） | `e2e/run.sh <go\|kotlin\|rails\|laravel> <typle-r のチェックアウト>`。ビルドがなければ `npm run build` してから Playwright を走らせる |
| `e2e/proxy.test.cjs`（新規） | プロキシの単体テスト（`node --test`） |
| `server/internal/session/cache.go`（新規） | `session_data` Cookie（Better Auth の compact）を作る・読む |
| `server/internal/session/cookies.go`（新規） | Cookie の名前・属性と、`Set-Cookie` の値を作る |
| `server/internal/auth/`（新規パッケージ） | `/api/auth/*` の経路。`paths.go`・`getsession.go`・`signout.go`・`demo.go`・`local.go`・`social.go`・`state.go`・`callback.go`・`github.go`・`sid.go`・`oidc.go`・`ratelimit.go`・`users.go` |
| `server/internal/web/account.go` | `signedIn` がキャッシュを読む。`fresh` で読まない |
| `server/internal/web/signout_everywhere.go`（新規） | `/api/account/signout-everywhere` |
| `server/internal/web/demo_reset.go`（新規） | `/api/demo/reset` |
| `server/internal/web/web.go`・`config.go` | 経路表と設定 |
| `server/internal/store/auth.go`（新規） | ユーザー・アカウント・セッション・verification の読み書き |
| `server/internal/workspace/demo.go`（新規） | `demoWorkspace`・`sampleLists`・`followOfficialPack` の移植 |
| `server/vercel/vercel.go`・`server/cmd/typle-web/main.go` | 新しい設定を読む |
| `docs/better-auth-contract.md`（新規） | Kotlin・Rails・Laravel のための覚え書き |
| `.github/workflows/ci.yml`・`README.md` | E2E のジョブと文書 |

`server/internal/auth` は `web` から呼ばれる。`web` の `reply`・`Refuse`・`securityHeaders` を使うので、`web` の中の小さな interface を通して渡す（循環 import を作らない）。あるいは `auth` を `web` の中のファイル群にしてもよい。どちらにするかは実装する人に任せる。

---

### Task 1: プロキシと E2E の仕組み、落ちる E2E の一覧

**Files:**
- Create: `e2e/proxy.cjs`, `e2e/backends.cjs`, `e2e/playwright.config.cjs`, `e2e/run.sh`, `e2e/proxy.test.cjs`, `e2e/README.md`
- Modify: `package.json` がなければ作らない。`node --test tests/*.test.cjs e2e/*.test.cjs` で走らせる

**Interfaces:**
- Produces: `startProxy({ port, backendUrl, nextUrl }) -> Promise<http.Server>`（`e2e/proxy.cjs` の export）。`e2e/run.sh <backend> <typle-r>`。環境変数 `TYPLE_R`（typle-r のチェックアウト）・`TYPLE_E2E_BACKEND`（`go` など）・`DATABASE_URL`。

- [ ] **Step 1: プロキシのテストを書く**（`e2e/proxy.test.cjs`）

```js
test('/api goes to the backend, everything else to Next.js', async () => {
  // 2つの http.Server を立て、それぞれ自分の名前を返す。startProxy を 0 番ポートで起動する
  assert.equal(await text(`${proxy}/api/health`), 'backend /api/health')
  assert.equal(await text(`${proxy}/api`), 'backend /api')
  assert.equal(await text(`${proxy}/home?x=1`), 'next /home?x=1')
  assert.equal(await text(`${proxy}/apix`), 'next /apix')
})
test('headers, status, Set-Cookie and redirects pass through unchanged', async () => {
  // 送った Cookie・Origin・Host が届く。302 と Location は追わずにそのまま返る。Set-Cookie が2つあれば2つとも返る
})
test('X-Forwarded-For carries the client address', async () => {
  // 届いた x-forwarded-for が '127.0.0.1'（あるいは '::ffff:127.0.0.1'）
})
test('a backend that is down is a 502', async () => { /* 届かないポートを指すと 502 */ })
```

- [ ] **Step 2: 走らせて落ちることを確かめる**

Run: `node --test e2e/proxy.test.cjs`
Expected: FAIL（`Cannot find module './proxy.cjs'`）

- [ ] **Step 3: `e2e/proxy.cjs` に `startProxy` を書く**

`node:http` の `request` で中継する。本文はストリームのまま流し、`Host` は書き換えない。`X-Forwarded-For` に接続元を足す（Next.js の `next start` と同じく、Better Auth のレート制限がこれを読む）。直接起動したら `PORT`（既定 3101）・`TYPLE_E2E_BACKEND_URL`・`TYPLE_E2E_NEXT_URL` で受ける。

- [ ] **Step 4: 通ることを確かめる**

Run: `node --test e2e/proxy.test.cjs`
Expected: PASS（4件）

- [ ] **Step 5: `e2e/backends.cjs` と `e2e/playwright.config.cjs` と `e2e/run.sh` を書く**

- `backends.cjs` は `{ go: { port: 3110, command: 'go run ./server/cmd/typle-web -addr 127.0.0.1:3110', cwd: <リポジトリのルート> } }`。Kotlin・Rails・Laravel の行は、それぞれの計画で足す。
- 設定は `.cjs` にする。`@playwright/test` は `path.join(process.env.TYPLE_R, 'node_modules/@playwright/test')` から `require` する。テストが読む `@playwright/test` と同じ1つにするため。
  - `testDir` は `${TYPLE_R}/tests/e2e`。
  - `use.baseURL` は `http://127.0.0.1:3101`。
  - `workers`・`timeout`・`expect`・`retries` は typle-r の `playwright.config.ts` と同じ値にする。
- `webServer` は次の4つ。
  1. Next.js: `node node_modules/next/dist/bin/next start -p 3102 -H 127.0.0.1`（cwd は `TYPLE_R`）。
  2. 偽の Sparklingstadt ID: `node tests/e2e/fakeSid.cjs`（cwd は `TYPLE_R`）。
  3. 実装: `backends.cjs` の行。
  4. プロキシ: `node e2e/proxy.cjs`。`url` は `http://127.0.0.1:3101/api/health`。
- Next.js と実装には、typle-r の `playwright.config.ts` の `env` を全部渡す。加えて `DATABASE_URL` を渡す。
- `run.sh` の動き:
  - `TYPLE_R/.next/BUILD_ID` がなければ `npm run build` する。
  - `DATABASE_URL` がなければ止める。
  - `node "$TYPLE_R/node_modules/@playwright/test/cli.js" test --config e2e/playwright.config.cjs` を走らせる。

- [ ] **Step 6: 今の Go で走らせ、落ちる spec を一覧にする**

Run: `scripts/migrate-test-db.sh "$DATABASE_URL" && TYPLE_R=../typle-r e2e/run.sh go ../typle-r`
Expected: 起動はでき、ログインまわりが落ちる。少なくとも `github-login`・`sid-login`・`demo-login`・`sessions`・`removed`・`security-headers` の一部。落ちた spec とテストの名前を `e2e/README.md` の「Go の出発点」に書く。ページだけのテストが落ちたら、プロキシか設定の誤りなので、ここで直す。

- [ ] **Step 7: Commit**

```bash
git add e2e
git commit -m "typle-r の E2E を、プロキシの後ろの実装に向けて走らせる仕組みを足す"
```

---

### Task 2: 設定と経路表

**Files:**
- Modify: `server/internal/web/config.go`, `server/internal/web/web.go`, `server/vercel/vercel.go`, `server/cmd/typle-web/main.go`
- Create: `server/internal/auth/paths.go`
- Test: `server/internal/web/config_test.go`（新規）、`server/internal/auth/paths_test.go`（新規）

**Interfaces:**
- Produces（`web.Config` に足すフィールド）:
  - `LocalLogin bool`
  - `GitHub *auth.OAuthClient`（ID と secret。両方なければ nil）
  - `SID *auth.SIDConfig`（Issuer・ID・Secret。`AUTH_SID_ISSUER`・`AUTH_SID_ID` がなければ nil）
  - `CronSecret string`
  - `CookieCacheSeconds int`
  - `GitHubEndpoints auth.GitHubEndpoints`（テストで差し替える。既定は本物の3つの URL）
- Produces: `auth.PathAllowed(method, path string, localLogin, demoLogin bool) bool`。`web.LocalLoginAllowed(getenv func(string) string, base *url.URL) bool`。`auth.CookieCacheSeconds(value string) int`。

- [ ] **Step 1: テストを書く**

```go
func TestPathAllowed(t *testing.T) {
	cases := []struct{ method, path string; local, demo, want bool }{
		{"GET", "/api/auth/get-session", false, false, true},
		{"POST", "/api/auth/get-session", false, false, false},
		{"POST", "/api/auth/sign-out", false, false, true},
		{"POST", "/api/auth/sign-in/social", false, false, true},
		{"GET", "/api/auth/callback/github", false, false, true},
		{"GET", "/api/auth/callback/sid", false, false, true},
		{"GET", "/api/auth/callback/ffpf", false, false, false},
		{"POST", "/api/auth/sign-in/local", false, false, false},
		{"POST", "/api/auth/sign-in/local", true, false, true},
		{"POST", "/api/auth/sign-in/demo", false, true, true},
		{"POST", "/api/auth/sign-in/email", true, true, false},
		{"GET", "/api/auth/session", false, false, false},
	}
	// それぞれ PathAllowed(c.method, c.path, c.local, c.demo) == c.want
}
func TestCookieCacheSeconds(t *testing.T) {
	// "" → 300, "3" → 3, "300" → 300, "301" → 300, "0" → 300, "1.5" → 300, "-1" → 300, " 3" → 300
}
func TestLocalLoginAllowed(t *testing.T) {
	// LOCAL_DEVELOPMENT_LOGIN=1 で http://127.0.0.1:3101 → true。http://localhost → true。https://127.0.0.1 → false
	// VERCEL=1 → false。http://192.168.1.5 は LOCAL_DEVELOPMENT_LAN_HOST=192.168.1.5 のときだけ true。http://8.8.8.8 → false
	// LOCAL_DEVELOPMENT_LOGIN がない → false
}
func TestUnknownAuthPathIsNotFound(t *testing.T) {
	// New(...) に GET /api/auth/list-sessions → 404 {"error":"notFound"}、セキュリティのヘッダー5つ付き
	// POST /api/auth/sign-in/local（LocalLogin=false）→ 404
}
```

- [ ] **Step 2: 走らせて落ちることを確かめる**

Run: `go test ./server/internal/auth/ ./server/internal/web/ -run 'PathAllowed|CookieCache|LocalLogin|UnknownAuthPath'`
Expected: FAIL（未定義）

- [ ] **Step 3: 実装する**

- `PathAllowed` は typle-r の `authPathAllowed`（`src/server/authPaths.ts`）の移植。
- `LocalLoginAllowed` は `src/server/settings.ts` の `localLoginAllowed` に、`VERCEL != "1"` を加えたもの。
- `LoginFromEnv` は新しい環境変数を読む。
- `New` は `/api/auth/` で始まるパスを `PathAllowed` で判定し、外れたら 404 にする。通ったものは Task 3 以降の各経路へ渡す。
- `/api/account/signout-everywhere` と `/api/demo/reset` は経路表に足す（405 の Allow は `POST`・`GET`）。この段階では中身は 404 のままでよい。

- [ ] **Step 4: 通ることを確かめる**

Run: `go vet ./... && go test ./...`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add server
git commit -m "Go の設定に typle-r のログインの環境変数を足し、/api/auth の開ける経路を決める"
```

---

### Task 3: セッションの Cookie と `session_data`（Cookie のキャッシュ）

**Files:**
- Create: `server/internal/session/cache.go`, `server/internal/session/cookies.go`
- Modify: `server/internal/web/account.go`
- Test: `server/internal/session/cache_test.go`, `server/internal/web/sessions_test.go`
- Create: `server/internal/session/testdata/compact-cache.json`（Better Auth 自身が作った値）

**Interfaces:**
- Produces:
  - `session.CachePayload{ Session SessionRow; User UserRow; UpdatedAt int64; Version string }`
  - `session.SessionRow{ ID, Token, UserID string; ExpiresAt, CreatedAt, UpdatedAt time.Time; IPAddress, UserAgent *string }`
  - `session.UserRow{ ID, Name, Email string; EmailVerified bool; Image *string; CreatedAt, UpdatedAt time.Time }`
  - `session.EncodeCache(p CachePayload, secret string, maxAge time.Duration, now time.Time) (string, error)`
  - `session.DecodeCache(value, secret string, now time.Time) (CachePayload, bool)`
  - `session.Cookie{ Name string; Path string; MaxAge *int; HTTPOnly, Secure bool; SameSite string }`
  - `session.Cookies(secure bool, cacheSeconds int) (token, data, dontRemember Cookie)`
  - `session.SetCookie(c Cookie, value string) string`（`Set-Cookie` の値）、`session.Expire(c Cookie) string`
  - `(*server).signedIn(w, r, fresh bool)`（引数を足す）

compact の形（`better-auth/dist/cookies/index.mjs` の `setCookieCache`・`decodeCookieCache`）:
- Cookie の値は `base64url(JSON.stringify({ session: <payload>, expiresAt: <ms>, signature }))`（パディングなし）。
- `<payload>` は `{ session, user, updatedAt: <ms>, version: "1" }`。
- `signature` は `HMAC-SHA256(secret, JSON.stringify({ ...<payload>, expiresAt }))` を base64url（パディングなし）にしたもの。
- 検証では、受けた JSON の `session` オブジェクトの**生のバイト列**の末尾の `}` を `,"expiresAt":<n>}` に置き換えて HMAC を取る。JS の `JSON.parse` から `JSON.stringify` に戻した文字列は、Better Auth が作った文字列と同じになるため、Go で並べ直してはいけない。
- 日付は JS の `toISOString()` の形（`2026-11-28T01:02:03.004Z`）。
- 有効な条件は次の3つ。
  - `expiresAt` が今より後。
  - `session.session.token` が `session_token` の token と同じ。
  - `session.session.expiresAt` が今より後。
- 4KB を超えると Better Auth は `.0`・`.1` に分ける。typle-r のユーザーの行は小さいので、分けずに書く。読むときも分かれたものは読まない（読めなければ DB を読む）。

- [ ] **Step 1: Better Auth が作った値を fixture にする**

Better Auth の `setCookieCache` が作る値を1つ作る。固定の secret・時刻・セッションの行で作り、出た値と入力を `server/internal/session/testdata/compact-cache.json` に書く。

- スクリプトは `scripts/make-cache-fixture.cjs`。typle-r のチェックアウトを引数に取り、その `node_modules` から Better Auth を読む。typle-r の側には何も置かない。
- secret は `typle-fixture-secret`。
- 時刻は `Date.now` を固定の値に差し替える。
- 呼び方は、`betterAuth({ secret, baseURL: 'http://127.0.0.1:3101', session: { cookieCache: { enabled: true, maxAge: 300 } } })` の `$context` を使う。最小の `ctx`（`context`・`setCookie` を持つ）で `setCookieCache` を呼び、`setCookie` に渡された値を取る。

- [ ] **Step 2: テストを書く**

```go
func TestDecodeCacheReadsBetterAuthsValue(t *testing.T) {
	// fixture の値を、fixture の now で DecodeCache → ok、Session.Token と User.ID が fixture と同じ
}
func TestEncodeCacheRoundTrips(t *testing.T) {
	// EncodeCache で作った値を DecodeCache で読むと同じ中身
	// さらに fixture と同じ入力・時刻で EncodeCache した値の署名を、Better Auth の方法で確かめて通る
}
func TestDecodeCacheRefuses(t *testing.T) {
	// 署名を1文字変える → false。secret が違う → false。expiresAt が過去 → false
	// session.expiresAt が過去 → false。base64 でない → false。JSON でない → false
}
func TestCookies(t *testing.T) {
	// secure=false: "better-auth.session_token"（Max-Age=2592000）・"better-auth.session_data"（Max-Age=cacheSeconds）
	//   どちらも Path=/、HttpOnly、SameSite=Lax、Secure なし
	// secure=true: "__Secure-better-auth.session_token"・"__Secure-better-auth.session_data"、Secure 付き
}
// server/internal/web/sessions_test.go
func TestWorkspaceIsServedFromTheCookieCacheUntilItEnds(t *testing.T) {
	// DB に行のない token と、その token の有効な session_data を送ると、GET /api/workspace は 200（DB の行を読まない）
	// session_data の expiresAt が過ぎていれば 401
}
func TestCookieCacheOfAnotherTokenIsIgnored(t *testing.T) {
	// session_data の token が session_token と違う → DB を読む（行がなければ 401）
}
```

- [ ] **Step 3: 走らせて落ちることを確かめる**

Run: `go test ./server/internal/session/ ./server/internal/web/ -run 'Cache|Cookies'`
Expected: FAIL

- [ ] **Step 4: 実装する**

- `signedIn` の流れ:
  - `fresh` が false で、`session_data` が `DecodeCache` で読め、token が合うとき: そのユーザーを返す。DB は読まない。
  - それ以外: 今までどおり行を読む。
- デモアカウントを `DEMO_LOGIN` で断るのは、どちらの道でも同じにする。
- `/api/workspace`・`/api/workspace/records` は `fresh=false` で呼ぶ。

- [ ] **Step 5: 通ることを確かめる**

Run: `go vet ./... && go test ./...`
Expected: PASS

- [ ] **Step 6: Commit**

```bash
git add server scripts/make-cache-fixture.cjs
git commit -m "Go で Better Auth の Cookie のキャッシュ（session_data）を読み書きする"
```

---

### Task 4: `get-session` と `sign-out`

**Files:**
- Create: `server/internal/auth/getsession.go`, `server/internal/auth/signout.go`, `server/internal/store/auth.go`
- Test: `server/internal/auth/getsession_test.go`, `server/internal/auth/signout_test.go`, `server/internal/store/auth_test.go`

**Interfaces:**
- Consumes: Task 3 の `session.*`。
- Produces（`store.Store` のメソッド）:
  - `FindSession(ctx, token string) (session.SessionRow, session.UserRow, bool, error)`
  - `DeleteSession(ctx, token string) error`
  - `DeleteUserSessions(ctx, userID string) error`
  - `CreateSession(ctx, userID string, expiresAt time.Time, ip, userAgent string) (session.SessionRow, error)`
  - `FindUser(ctx, id string) (session.UserRow, bool, error)`
  - `CreateUser(ctx, u session.UserRow) (session.UserRow, error)`
- Produces: `auth.SID_RELOGIN_COOKIE = "typle-sid-relogin"`。`auth.ReloginSetCookie(secure bool) string`（`Max-Age=2592000`）。`auth.ReloginExpire(secure bool) string`。

`get-session`（`better-auth/dist/api/routes/session.mjs`）:
- `Cache-Control: no-store` と `Pragma: no-cache` を付ける。答えの JSON は `{ session, user }` か `null`（どちらも 200）。
- token の Cookie がない・署名が合わない → `null`。
- 有効な `session_data` → その中身を返す（DB を読まない）。
- 無効な `session_data` → それを消す Cookie を付けて、DB を読む。
- 行がない・期限切れ → `session_token`・`session_data` を消す Cookie を付けて `null`。期限切れの行は消す。
- 行がある → 新しい `session_data` を置いて返す。延長はしない（`disableSessionRefresh`）。
- DB が読めない → 500。本文は Better Auth の `APIError` の形（`{"code":"FAILED_TO_GET_SESSION","message":"Failed to get session"}`）にする。ソースで確かめる。
- デモアカウントのセッションも、`DEMO_LOGIN` に関係なくそのまま返す。Better Auth の `get-session` はデモを断らない。断るのは、データを読む経路の `signedIn` だけ。

`sign-out`（`sign-out.mjs` と `sidLogin.ts` の `sidRelogin`）:
- 書き込みなので、Cookie があれば Origin（なければ Referer）が AUTH_URL のオリジンと同じでなければ 403 `{"code":"INVALID_ORIGIN",…}`（`origin-check.mjs` の `validateOrigin`）。
- token があれば行を消す（DB のエラーは記録だけして続ける）。
- `session_token`・`session_data`・`dont_remember` を消す Cookie と、`typle-sid-relogin=1` を付けて、200 `{"success":true}` を返す。

- [ ] **Step 1: テストを書く**

```go
func TestGetSessionWithoutCookieIsNull(t *testing.T)            // 200、本文 null、Cache-Control: no-store
func TestGetSessionReadsTheRowAndSetsTheCache(t *testing.T)     // 200、user.id と session.token が行と同じ、Set-Cookie に better-auth.session_data
func TestGetSessionIsServedFromTheCache(t *testing.T)           // 行を消したあとも、session_data を送れば 200
func TestGetSessionOfAnExpiredRowIsNullAndRemovesIt(t *testing.T) // null、Set-Cookie で session_token と session_data に Max-Age=0、行が消える
func TestGetSessionWithATamperedCacheReadsTheRow(t *testing.T)  // session_data に Max-Age=0、行の中身を返す
func TestGetSessionWhenTheDatabaseIsDown(t *testing.T)          // 500、Cookie は消さない
func TestSignOutDeletesTheRowAndLeavesTheReloginCookie(t *testing.T) // 200 {"success":true}、行が消える、typle-sid-relogin=1; Max-Age=2592000
func TestSignOutFromAnotherOriginIsRefused(t *testing.T)        // Cookie あり・Origin が別 → 403、行は残る
func TestSignOutWithoutASessionStillAnswers(t *testing.T)       // Cookie なし → 200 {"success":true}
```

store のテストは `TYPLE_TEST_DATABASE_URL` があるときだけ動く（今の `helpers_test.go` の形）。

- [ ] **Step 2: 走らせて落ちることを確かめる**

Run: `go test ./server/internal/auth/ ./server/internal/store/ -run 'GetSession|SignOut|Session'`
Expected: FAIL

- [ ] **Step 3: 実装する**

セッションの行の `id` と `token` は Better Auth と同じ作り方にする。`generateId`（32文字の英数字）と `generateRandomString(32)`（英数字）。`@better-auth/core` で確かめる。

- [ ] **Step 4: 通ることを確かめる**

Run: `go vet ./... && TYPLE_TEST_DATABASE_URL=$DATABASE_URL go test ./...`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add server
git commit -m "Go で /api/auth/get-session と sign-out に答える"
```

---

### Task 5: 開発用のログイン、デモのログイン、レート制限

**Files:**
- Create: `server/internal/auth/local.go`, `server/internal/auth/demo.go`, `server/internal/auth/ratelimit.go`
- Test: `server/internal/auth/local_test.go`, `server/internal/auth/demo_test.go`, `server/internal/auth/ratelimit_test.go`

**Interfaces:**
- Consumes: Task 4 の store のメソッド。Task 6 の `web.ResetDemo`（デモのユーザーを初めて作ったときに呼ぶ。Task 6 より先に作るときは、`func(ctx) error` を受け取る形にしておく）。
- Produces: `auth.LocalUser = {ID: "github:0", Name: "ローカル練習用", Image: ""}`。`auth.DemoUser = {ID: "demo:shared", Name: "デモアカウント", Image: ""}`。`auth.NewLimiter(now func() time.Time) *Limiter`、`(*Limiter).Allow(path, ip string) (ok bool, retryAfter int)`。

- 両方のログインとも、`formCsrfMiddleware` と同じ確かめ方をする（`origin-check.mjs` の `validateFormCsrf`）。
  - Cookie があれば Origin を確かめる。
  - `Sec-Fetch-Site: cross-site` かつ `Sec-Fetch-Mode: navigate` なら 403。
  - `Sec-Fetch-*` か Origin・Referer があれば、Origin を確かめる。
- ユーザーがいなければ作る。アドレスは `<id>@users.invalid`、`email_verified=true`。
- セッションは、開発用が30日、デモが2日。Cookie を置き、200 `{"user":{"id","name","image"}}` を返す。
- 無効なときは 404 `{"error":"notFound"}`（`PathAllowed` で先に落ちる）。
- レート制限（`better-auth/dist/api/rate-limiter/index.mjs`）:
  - 有効になるのは `NODE_ENV=production` のときだけ（Better Auth の既定と同じ）。
  - 数える鍵は `X-Forwarded-For` の最初の値と、パス。IP が取れなければ、パスごとに1つの共有の箱で数える。
  - 規則は次のとおり。
    - 既定: 10 秒に 100 回
    - `/sign-in/social`: 60 秒に 100 回
    - `/sign-in/demo`: 60 秒に 20 回
    - `/get-session`: 10 秒に 1000 回
    - `/sign-in/local`: 10 秒に 3 回
  - 超えたら 429。本文と `X-Retry-After` はソースで確かめる。
- E2E の設定では、実装に `NODE_ENV=production` を渡す。Next.js と同じ条件で数えるため。

- [ ] **Step 1: テストを書く**

```go
func TestDemoLoginMakesTheUserOnceAndATwoDaySession(t *testing.T) // 1回目でユーザーができ reset が1回呼ばれる、2回目は呼ばれない、expires_at が now+48h
func TestDemoLoginAnswersTheUser(t *testing.T)                    // 200 {"user":{"id":"demo:shared","name":"デモアカウント","image":""}}、Set-Cookie に session_token と session_data
func TestDemoLoginFromACrossSiteNavigationIsRefused(t *testing.T) // Sec-Fetch-Site: cross-site + Sec-Fetch-Mode: navigate → 403
func TestLocalLoginSignsInAsGithub0(t *testing.T)                 // LocalLogin=true で 200、user.id "github:0"、30日
func TestLimiterRules(t *testing.T)                               // /sign-in/demo の21回目が false、61秒後に true。/get-session は1000回まで true。IP ごとに別
```

- [ ] **Step 2: 走らせて落ちることを確かめる**

Run: `go test ./server/internal/auth/ -run 'DemoLogin|LocalLogin|Limiter'`
Expected: FAIL

- [ ] **Step 3: 実装する**

- [ ] **Step 4: 通ることを確かめる**

Run: `go vet ./... && TYPLE_TEST_DATABASE_URL=$DATABASE_URL go test ./...`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add server
git commit -m "Go で開発用とデモのログインに答え、Better Auth と同じ規則でレート制限する"
```

---

### Task 6: すべての端末からのログアウトと、デモのリセット

**Files:**
- Create: `server/internal/web/signout_everywhere.go`, `server/internal/web/demo_reset.go`, `server/internal/workspace/demo.go`
- Test: `server/internal/web/signout_everywhere_test.go`, `server/internal/web/demo_reset_test.go`, `server/internal/workspace/demo_test.go`

**Interfaces:**
- Consumes: Task 3 の `signedIn(w, r, true)`。Task 4 の `DeleteUserSessions`。今の `store.ReadRevision`・`WriteRevision`。
- Produces: `workspace.DemoWorkspace(now time.Time) (lists []workspace.List, packs []workspace.Pack, devices []workspace.Device, interests []string, err error)`（`store` は `workspace` を import しているので、`store.Change` は返さない）。`web.ResetDemo(ctx, st Store, now time.Time) (revision int, err error)` が、それを `store.Change` に詰める。

- `signout-everywhere` は `accountApi.ts` の `answerSignOutEverywhere` と `withSidRelogin` の移植。順は設計書のとおり（503 → 405 → 403 → fresh で読む → 403 demoAccount → 消す → 204）。
  - 204 には `Cache-Control: private, no-store` と `Vary: Cookie` を付ける。
  - `Set-Cookie` は3つ。`session_token` と `session_data` を `Max-Age=0` で消し、`typle-sid-relogin=1` を置く。
- `demo/reset` は `demoReset.ts` の移植。
  - 一定時間で比べる（`crypto/subtle.ConstantTimeCompare`）。`CRON_SECRET` が空なら、何とも一致しない。
  - 終わったデモのセッション（`user_id='demo:shared' AND expires_at < now`）を消す。
  - `ReadRevision` → `WriteRevision(revision)`。衝突なら3回まで試す。
- `DemoWorkspace` は次の3つの移植。
  - `src/server/demoWorkspace.ts`
  - `src/lib/sampleLists.ts`（57 行）
  - `followOfficialPack`（`src/lib/packs/catalog.ts`）
  
  新しいパックとリストの ID は `demo-<catalogId>`・`demo-<catalogId>-<n>`。週の始まりは日本時間の月曜 0:00。

- [ ] **Step 1: テストを書く**

```go
func TestSignOutEverywhereDeletesEveryRow(t *testing.T)   // 2つの行 → 204、行は0、Set-Cookie 3つ（2つは Max-Age=0、typle-sid-relogin=1）
func TestSignOutEverywhereRefusals(t *testing.T)          // BaseURL なし → 503 authUnavailable、GET → 405 Allow: POST、Origin なし → 403 forbiddenRequest
                                                         // 行なし（session_data があっても）→ 401 loginRequired、demo:shared → 403 demoAccount
func TestSignOutEverywhereWhenTheDatabaseFails(t *testing.T) // 消すのに失敗 → 503 databaseUnavailable、Set-Cookie なし
func TestDemoReset(t *testing.T)                          // Authorization なし → 401、Bearer wrong → 401、DEMO_LOGIN なし → 404
                                                         // 正しい → 200 {"revision": n}、n は前の revision+1、終わったデモの行が消え、生きている行は残る
func TestDemoWorkspaceMatchesTypleR(t *testing.T)         // 固定の now（2026-11-25T03:00:00Z）で、lists・packs・devices・interests が fixture と JSON として等しい
```

`TestDemoWorkspaceMatchesTypleR` の fixture は typle-r で作る。`demoWorkspace(new Date('2026-11-25T03:00:00Z'))` を JSON にし、`server/internal/workspace/testdata/demo-workspace.json` に置く。作るスクリプトは `scripts/make-demo-fixture.cjs`。typle-r のチェックアウトを引数に取り、typle-r の単体テストと同じく `require('<typle-r>/tests/register.cjs')` で `.ts` を読めるようにしてから、`src/server/demoWorkspace.ts` を `require` する。乱数の ID（記録の id など）が出るところは、fixture と比べる前に両方から消す。

- [ ] **Step 2: 走らせて落ちることを確かめる**

Run: `go test ./server/internal/web/ ./server/internal/workspace/ -run 'SignOutEverywhere|DemoReset|DemoWorkspace'`
Expected: FAIL

- [ ] **Step 3: 実装する**

- [ ] **Step 4: 通ることを確かめる**

Run: `go vet ./... && TYPLE_TEST_DATABASE_URL=$DATABASE_URL go test ./...`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add server scripts/make-demo-fixture.cjs
git commit -m "Go ですべての端末からのログアウトと、デモアカウントのリセットに答える"
```

---

### Task 7: ログインの開始（`sign-in/social`）

**Files:**
- Create: `server/internal/auth/social.go`, `server/internal/auth/state.go`, `server/internal/auth/oidc.go`（ディスカバリー文書と JWKS を読む部分）
- Modify: `server/internal/store/auth.go`（verification）
- Test: `server/internal/auth/social_test.go`, `server/internal/auth/state_test.go`

**Interfaces:**
- Produces:
  - `store.CreateVerification(ctx, identifier, value string, expiresAt time.Time) error`
  - `store.TakeVerification(ctx, identifier string) (value string, ok bool, err error)`（読んで消す）
  - `auth.StateData{ CallbackURL, CodeVerifier, ErrorURL string; ExpiresAt int64; OAuthState, IDTokenNonce string }`
  - `auth.NewState(...) (state string, data StateData)`
  - `auth.SIDDiscovery{ AuthorizationEndpoint, TokenEndpoint, JWKSURI, Issuer string }`
  - `auth.LoadSIDDiscovery(ctx, issuer string, client *http.Client) (SIDDiscovery, error)`

状態の置き方（`better-auth/dist/state.mjs` の `generateGenericState`。`storeStateStrategy` は既定の `"database"`）:
- `state` は 32 文字の乱数。
- verification の行を作る。`identifier` は `getAuthStateVerificationIdentifier(state)` の値（`@better-auth/core/utils/state` で確かめる）、`value` は `JSON.stringify({...stateData, oauthState: state})`、期限は 10 分。
- 署名付きの Cookie `better-auth.state`（`Max-Age=300`）に `state` を置く。
- `stateData` は `callbackURL`・`codeVerifier`（128 文字）・`errorURL`（`errorCallbackURL`）・`expiresAt`（今＋10分、ms）・`idTokenNonce`（sid だけ、32 文字）。

`sign-in/social` の流れ（`sign-in.mjs` の `signInSocial`、`origin-check.mjs` の `originCheckMiddleware`）:
1. Cookie があれば Origin を確かめる。
2. `callbackURL`・`errorCallbackURL` が信頼できるオリジン（AUTH_URL のオリジン）か、相対パスかを確かめる。外れたら 403。
3. `idToken` があれば 400（typle-r の `authPaths`）。
4. `provider` が `github`（設定があるとき）か `sid`（設定があるとき）でなければ 404 `{"code":"PROVIDER_NOT_FOUND",…}`。
5. 状態を作る。
6. 認可の URL を作り、200 `{"url": "...", "redirect": true}` と `Location` を返す。

認可の URL のクエリは `response_type=code`・`client_id`・`state`・`scope`（空なら付けない）・`redirect_uri`・`code_challenge_method=S256`・`code_challenge`。sid だけ `nonce` が付き、`typle-sid-relogin` があれば `prompt=login` も付く（`create-authorization-url.mjs`）。

| | GitHub | Sparklingstadt ID |
|---|---|---|
| 認可の URL | `https://github.com/login/oauth/authorize` | ディスカバリー文書の `authorization_endpoint` |
| scope | なし | `openid email profile` |
| `redirect_uri` | `<AUTH_URL>/api/auth/callback/github` | `<AUTH_URL>/api/auth/callback/sid` |

ディスカバリー文書は最初のログインのときに読み、プロセスの中に持つ（**設計者の判断**: 起動時に読むと、偽の Sparklingstadt ID より先に実装が起動したときに落ちるため）。

- [ ] **Step 1: テストを書く**

```go
func TestGithubLoginStarts(t *testing.T) {
	// POST {"provider":"github","callbackURL":"/play","errorCallbackURL":"/signin"}、Origin: AUTH_URL
	// → 200、url の origin+path が https://github.com/login/oauth/authorize、redirect_uri が <AUTH_URL>/api/auth/callback/github
	//   scope がない、client_id が設定の ID、state がある、code_challenge_method=S256
	// verification の行が1つでき、value の callbackURL が "/play"、Set-Cookie に better-auth.state（署名付き、Max-Age=300）
}
func TestSidLoginStartsWithNonceAndAsksForThePasswordAfterASignOut(t *testing.T) {
	// httptest のディスカバリー文書に向けて、scope "openid email profile"、nonce あり、prompt なし
	// typle-sid-relogin=1 を送ると prompt=login
}
func TestLoginMayOnlyComeBackToThisSite(t *testing.T) {
	// callbackURL "https://evil.example/" → 403、"//evil.example" → 403、errorCallbackURL "https://evil.example" → 403
	// "/play" と "<AUTH_URL>/play" は 200
}
func TestLoginWithAnIDTokenIsRefused(t *testing.T) // {"provider":"github","idToken":{"token":"x"}} → 400
func TestUnknownProviderIsNotFound(t *testing.T)   // {"provider":"google"} → 404
```

- [ ] **Step 2: 走らせて落ちることを確かめる**

Run: `go test ./server/internal/auth/ -run 'LoginStarts|ComeBack|IDToken|UnknownProvider'`
Expected: FAIL

- [ ] **Step 3: 実装する**

- [ ] **Step 4: 通ることを確かめる**

Run: `go vet ./... && TYPLE_TEST_DATABASE_URL=$DATABASE_URL go test ./...`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add server
git commit -m "Go で GitHub と Sparklingstadt ID のログインを始める"
```

---

### Task 8: ログインの戻り（`callback/github`・`callback/sid`）

**Files:**
- Create: `server/internal/auth/callback.go`, `server/internal/auth/github.go`, `server/internal/auth/sid.go`, `server/internal/auth/users.go`
- Modify: `server/internal/store/auth.go`（アカウント）、`server/internal/auth/oidc.go`（ID トークンの検証）
- Test: `server/internal/auth/callback_test.go`, `server/internal/auth/github_test.go`, `server/internal/auth/sid_test.go`

**Interfaces:**
- Consumes: Task 7 の状態と `SIDDiscovery`。Task 4 の store。
- Produces:
  - `store.FindAccount(ctx, providerID, accountID string) (userID string, ok bool, err error)`
  - `store.CreateAccount(ctx, userID, providerID, accountID string) error`（トークンの列は NULL）
  - `store.UpdateUserProfile(ctx, userID, name string, image *string) error`（空の名前なら名前を変えない。アドレスは変えない）
  - `auth.GithubUser(profile) (id, name, image string)`（`authUser.ts` の `githubUser` の移植）
  - `auth.SidUser(claims) (id, name string, err error)`（`sidLogin.ts` の `sidUser` の移植）
  - `auth.VerifyIDToken(token string, keys JWKS, issuer, audience, nonce string, now time.Time) (claims map[string]any, err error)`

戻りの流れ（`callback.mjs`、`state.mjs` の `parseGenericState`、`link-account.mjs` の `handleOAuthUserInfo`）:
1. `state` がない → `/signin?error=state_not_found`。
2. verification を読み、`state` Cookie を確かめたあとで消す（Cookie が違うときは消さない）。次のどれかなら `<errorURL か /signin>?error=state_mismatch` に戻す。
   - 行がない。
   - 署名付きの `state` Cookie と違う。
   - `expiresAt` が過ぎている。
   
   `state` Cookie は消す。
3. `error` パラメーターがあれば `<errorURL>?error=<それ>`。`code` がなければ `?error=no_code`。
4. トークンに換える。
   - GitHub: `POST https://github.com/login/oauth/access_token`（`client_id`・`client_secret`・`code`・`code_verifier`・`redirect_uri`、`Accept: application/json`）。そのあと `GET https://api.github.com/user`。
   - sid: `POST <token_endpoint>`（HTTP Basic、`grant_type=authorization_code`・`code`・`code_verifier`・`redirect_uri`）。そのあと ID トークンを JWKS で確かめる（ES256 と RS256、`iss`=ディスカバリーの `issuer`、`aud` に `AUTH_SID_ID`、`exp`、`nonce`=状態の `idTokenNonce`）。
   
   失敗したら `?error=unable_to_get_user_info`。コードは `oauth2/errors.mjs` の `OAUTH_CALLBACK_ERROR_CODES` で確かめる。
5. ユーザーを決める。
   - アカウントの行（`provider_id`、`account_id` は GitHub の数字の id か sid の sub）があれば、その行のユーザーにする。名前と画像を更新し、アドレスは変えない。
   - なければ、ユーザー（id は `github:<n>` か `sid:<sub>`、アドレスは `<id>@users.invalid`、`email_verified=true`）とアカウントの行を作る。
   - sid のアドレスが未確認・sub の形が違う → `?error=unable_to_get_user_info`。何も作らない。
6. 30日のセッションを作り、Cookie を置く。sid で `typle-sid-relogin` があれば消す。`callbackURL` へ 302 する。

GitHub のエンドポイント3つ（authorize・access_token・`/user`）は `GitHubEndpoints` で差し替えられるようにする。テストは httptest の偽の GitHub に向ける。

- [ ] **Step 1: テストを書く**

```go
func TestGithubCallbackMakesTheUserWithoutTheAddress(t *testing.T) {
	// 偽の GitHub: token → {"access_token":"t"}、/user → {"id":42,"login":"ann","name":"","avatar_url":"https://a/1"}
	// sign-in/social から始め、戻りの GET → 302 Location /play、Set-Cookie に session_token
	// typle_auth_users: id "github:42"、name "ann"、email "github:42@users.invalid"、email_verified true、image "https://a/1"
	// typle_auth_accounts: provider_id "github"、account_id "42"、トークンの列はすべて NULL
}
func TestGithubCallbackUpdatesTheNameButNotTheAddress(t *testing.T) // 2回目のログインで name が変わり、email はそのまま
func TestCallbackStateChecks(t *testing.T) {
	// state なし → /signin?error=state_not_found
	// 知らない state → /signin?error=state_mismatch
	// state Cookie なし・違う → state の errorURL（なければ /signin）へ state_mismatch、verification の行は消えない（docs/better-auth-contract.md）
	// 11分後 → state_mismatch
	// 同じ state を2回 → 2回目は state_mismatch
}
func TestSidCallbackMakesSidSub(t *testing.T)        // httptest の偽の Sparklingstadt ID（ES256）: id "sid:abc"、name は claims の name、トークンの列は NULL
func TestSidCallbackOfALinkedSubOpensThatUser(t *testing.T) // account(provider "sid", account_id "abc") が github:7 なら github:7 にログインし、sid:abc は作らない
func TestSidCallbackRefusesBadIDTokens(t *testing.T) {
	// 署名が別の鍵 / iss が違う / aud が違う / exp が過去 / nonce が違う / email_verified false
	// → どれも /signin?error=…、ユーザー・アカウント・セッションの行は増えない
}
func TestSidCallbackRemovesTheReloginCookie(t *testing.T) // typle-sid-relogin=1 を送ると Max-Age=0 で消える
func TestVerifyIDToken(t *testing.T)                 // ES256 と RS256 の正しいトークンが通り、kid のない鍵でも1つだけなら通る
```

- [ ] **Step 2: 走らせて落ちることを確かめる**

Run: `go test ./server/internal/auth/ -run 'Callback|VerifyIDToken'`
Expected: FAIL

- [ ] **Step 3: 実装する**

JWT・JWKS は標準ライブラリーで書く（**設計者の判断**: 確かめるのは ES256 と RS256 の2つだけで、教材として中身が見えるほうがよい）。

- [ ] **Step 4: 通ることを確かめる**

Run: `go vet ./... && TYPLE_TEST_DATABASE_URL=$DATABASE_URL go test ./...`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add server
git commit -m "Go で GitHub と Sparklingstadt ID のログインの戻りに答える"
```

---

### Task 9: E2E を全部通し、覚え書き・CI・文書を足す

**Files:**
- Create: `docs/better-auth-contract.md`
- Modify: `.github/workflows/ci.yml`, `README.md`, `e2e/README.md`, `server/internal/web/web.go`（パッケージの説明）, `server/cmd/typle-web/main.go`（説明）

- [ ] **Step 1: E2E を全部走らせる**

Run: `TYPLE_R=../typle-r e2e/run.sh go ../typle-r`
Expected: 全部 PASS（`screenshots.spec.ts` は darwin 以外では skip）。落ちたら、落ちたテストの経路について、ここまでの Task のテストに落ちる例を足してから直す。E2E だけを見て直さない。

- [ ] **Step 2: 覚え書きを書く**（`docs/better-auth-contract.md`）

Kotlin・Rails・Laravel を書く人が、Better Auth のソースを読まずに済むようにする。経路ごとに次をまとめ、ソースのファイル名を添える。
- 答え（状態コード・JSON）
- Cookie の名前と属性
- DB に書く行
- 確かめること（Origin・state・ID トークン）

compact のキャッシュの署名の作り方（生のバイト列で確かめること）と、Go で引っかかったところも書く。

- [ ] **Step 3: CI に E2E のジョブを足す**

- `e2e-go` を足す。PostgreSQL 17 を使い、`scripts/migrate-test-db.sh` で DB を作る。
- typle-r を README に書いた commit で取ってくる。
- `npm ci`、`npx playwright install --with-deps chromium`、`npm run build` のあとで `e2e/run.sh go`。
- `node --test` のジョブに `e2e/*.test.cjs` を足す。

- [ ] **Step 4: README を直す**

- 「実装している API」を、Go の行だけ全部の経路にする。ほかの3つは「`/api/health`・`/api/workspace`・`/api/workspace/records` だけ」と残す。
- 「4つとも毎回行を読む」を直す。Go はキャッシュを読む。
- 「テスト」に E2E の走らせ方を足す。
- 目的を「比較用」から「置き換えられることを確かめる教材」に書き換える。

- [ ] **Step 5: 全部のテストを走らせる**

Run: `gofmt -l server api && go vet ./... && TYPLE_TEST_DATABASE_URL=$DATABASE_URL go test ./... && node --test tests/*.test.cjs e2e/*.test.cjs`
Expected: `gofmt -l` が何も出さず、ほかは PASS

- [ ] **Step 6: Commit**

```bash
git add docs README.md e2e .github server
git commit -m "Go で typle-r の E2E を全部通し、Better Auth に合わせた細部を覚え書きに残す"
```
