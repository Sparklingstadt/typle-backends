# 完全な置き換え（3）：Rails の実装 計画

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** typle-r の画面（`next start`）の `/api/*` を Rails の実装だけに答えさせ、typle-r の Playwright の E2E を全部通す。Go（計画 1）と Kotlin（計画 2）と同じことを Rails でする。

**Architecture:** Go の実装（`server/internal/{auth,session,web,store}`）を Rails に移す。ふるまいの正は Better Auth 1.7.28 のソースだが、Go がそれを経路ごとに写し終えているので、**Go のコードとテストを移植の手本にし、Go のテストを Rails のテスト（minitest）として移す**。細部は `docs/better-auth-contract.md` にある。Rails らしさは今の `rails/` に合わせる（経路は `config/routes.rb`、答えはコントローラー、DB は ActiveRecord のモデル、純粋な処理は `app/lib/typle/`）。E2E の仕組み（`e2e/`）は計画 1 のものを使い、`e2e/backends.cjs` に Rails の行を足す。

**Tech Stack:** Ruby 3.4.1・Rails 8.1・pg・puma（今の `rails/Gemfile`）。**新しい gem は足さない。** 暗号は `openssl`、HTTP のクライアントは `net/http`、テストの偽サーバーは `WEBrick` が使えなければ `TCPServer` の小さな自前のもの（Ruby 3.4 に WEBrick は同梱されていないので、gem を足さずに書く）。

**Spec:** `docs/superpowers/specs/2026-11-28-full-backend-replacement-design.md`

**手本:** Go の実装と `docs/better-auth-contract.md`。Kotlin の計画（`2026-11-28-full-backend-replacement-kotlin.md`）はタスクの分け方の手本。ブランチは `rails-full-backend`（`kotlin-full-backend` の計画の commit の上）。

## Global Constraints

- 合わせる typle-r は v2.68.2（`400c716a`）、Better Auth は 1.7.28。Go と Rails が違うときは Better Auth のソース（`.superpowers/typle-r/node_modules/better-auth/dist`・`@better-auth/core/dist`。メインのチェックアウトの `/Users/liyur_qie/rossarte/typle-backends/.superpowers/typle-r`）を正とし、Go のほうが違っていれば報告する（Go は直さない）。
- 経路ごとに、typle-r と同じ状態コード・同じ JSON の値・同じ Cookie（名前・属性・順）・同じ DB の結果で答える。`session_data` の値は Better Auth とバイト単位で同じにする（Go の fixture で確かめる）。
- typle-r のファイルも、Go と Kotlin のファイルも変えない（`e2e/backends.cjs`・CI・文書は除く）。
- `/api/*` のすべての答えに、今の `Typle::BackendGate` のセキュリティヘッダーと `x-typle-backend: rails` を付ける（`/api/auth/*` も）。`TYPLE_BACKEND_COMPARE` が `1` でなければ全部 `404` のまま。
- `BackendGate` は `CONTENT_TYPE` を `application/octet-stream` に差し替え、元の値を `env["typle.content_type"]` に置く。`/api/auth/*` の本文の読み方もそこから `Content-Type` を読み、本文は `request.body` の生のバイト列から読む（Rails の params に読ませない）。
- 開けていない `/api/auth/*` は `404 {"error":"notFound"}`（typle-r の `reply` の形。末尾に改行）。開けるのは Go と同じ7つ（`local` と `demo` は条件付き）。
- Better Auth の答えの JSON は末尾に改行なし（`docs/better-auth-contract.md` の「答えの書き方」）。`ApplicationController#reply` は使わない。
- APIError でない失敗（DB など）は本文も Cookie もない 500。`ApplicationController` の `rescue_from`（503）を `/api/auth/*` に効かせない。
- アカウントの行にプロバイダーのトークンを残さない。セッションは30日で延長しない。デモのセッションは2日。Cookie のキャッシュの窓は `COOKIE_CACHE_SECONDS`（1〜300 の整数、それ以外は 300）。
- 環境変数の名前は Go と同じ（`docs/better-auth-contract.md` の「設定」）。設定は今の `ApplicationController#login_settings` のように、環境変数の値ごとに一度だけ読む。
- DB の文は ActiveRecord（モデルと `connection.exec_query`・`select_value` など）で書いてよい。Rails のトランザクションを使う。
- Puma は複数のスレッドで動く。プロセスの中に持つもの（レート制限・ディスカバリー・JWKS）は `Mutex` か `Concurrent::Map` で守る。
- 既存の 113 件のテストを壊さない。

## Review Focus

Go の計画の Review Focus 1〜5 と同じ（改ざんされた `session_data`、よそへ戻す `callbackURL`、`state` の確かめ方〔Cookie が通ったあとで行を消す〕、ID トークンの検証漏れ、DB が止まっているとき）。それぞれ、Go の同名のテストを移したものが Rails にあること。加えて:

6. **Ruby の暗号の作法**: ES256 の署名は JWT では r‖s の 64 バイト。OpenSSL の `verify` は DER を受けるので、`OpenSSL::ASN1::Sequence([Integer(r), Integer(s)]).to_der` に直してから渡す（長さが 64 でなければ断る）。HMAC の比較は `OpenSSL.fixed_length_secure_compare`（長さをそろえてから）。
7. **ブロッキングの I/O**: 外部への HTTP（GitHub・Sparklingstadt ID・JWKS）には `open_timeout`・`read_timeout` を付ける（ディスカバリー 10 秒、JWKS 5 秒、トークンと `/user` は 10 秒）。リダイレクトは追わない（`Net::HTTP` は追わない）。本文は 1 MiB まで。
8. **JSON のバイト列**: `JSON.generate` は `JSON.stringify` と同じく `<>&` をエスケープしないが、`script_safe` を有効にしないこと、U+2028/9 をそのまま書くこと、制御文字を小文字の `\u00xx` で書くことを、Go の `jsWriter` のテストを移して確かめる。

---

## 動かし方（全タスク共通）

```bash
cd rails && TYPLE_TEST_DATABASE_URL=postgresql://postgres:postgres@127.0.0.1:55450/typle_rails_test bin/rails test
```

1つのファイルだけなら `bin/rails test test/integration/auth_get_session_test.rb`。DB は `typle_rails_test`（Rails の作業専用。`scripts/migrate-test-db.sh` で作ってある）。`typle_e2e` は E2E と Kotlin が使うので、テストでは使わない。

## ファイルの構成

| Rails のファイル | 役目 | 手本（Go） |
|---|---|---|
| `app/lib/typle/auth_paths.rb` | 開ける経路 | `auth/paths.go` |
| `app/lib/typle/login_settings.rb`（広げる） | 設定 | `web/config.go` |
| `app/lib/typle/cookie_cache.rb` | `session_data` の作成と読み取り | `session/cache.go` |
| `app/lib/typle/auth_cookies.rb` | Set-Cookie の書式 | `session/cookies.go` |
| `app/lib/typle/oauth_state.rb`・`social.rb` | OAuth の状態、PKCE、認可の URL | `auth/state.go`・`social.go` |
| `app/lib/typle/oidc.rb` | ディスカバリー、JWKS、ID トークンの検証 | `auth/oidc.go` |
| `app/lib/typle/providers.rb`（大きければ `github.rb`・`sid.rb` に分ける） | 戻り、ユーザーの作り方 | `auth/github.go`・`sid.go`・`users.go`・`callback.go` |
| `app/lib/typle/rate_limit.rb` | レート制限 | `auth/ratelimit.go` |
| `app/lib/typle/demo_workspace.rb` | デモの見本 | `workspace/demo.go` |
| `app/models/auth_*.rb`・`verification.rb` など | ユーザー・アカウント・セッション・verification の読み書き | `store/auth.go` |
| `app/controllers/auth/base_controller.rb` | `/api/auth/*` の共通処理（本文、Origin、CSRF、Cookie を集めた答え、エラーの形、レート制限） | `web/web.go` の該当部分・`auth_body.go`・`auth_signout.go` の `checkOrigin`・`auth_login.go` |
| `app/controllers/auth/sessions_controller.rb` | `get-session`・`sign-out` | `auth_getsession.go`・`auth_signout.go` |
| `app/controllers/auth/logins_controller.rb` | 開発用・デモ | `auth_local.go`・`auth_demo.go` |
| `app/controllers/auth/social_controller.rb` | ログインの開始・戻り | `auth_social.go`・`auth_callback.go` |
| `app/controllers/accounts_controller.rb`・`demo_controller.rb` | すべての端末からのログアウト、デモのリセット | `signout_everywhere.go`・`demo_reset.go` |
| `test/integration/auth_*_test.rb`・`test/lib/*_test.rb` | 移したテスト | 同名の Go のテスト |

ファイルの分け方は手本にすぎない。1 つのファイルが 400 行を大きく超えそうなら分ける。

---

### Task 1: 設定と経路表

**手本:** Go の `auth/paths.go`・`web/config.go`・`web/web.go`（`New` の振り分け）。

- `LoginSettings` に Go の `Login` と同じ項目を足す（`local_login`・`github`・`sid`・`cron_secret`・`cookie_cache_seconds`・`node_env`）。
- `config/routes.rb` で `/api/auth/*` を受け、`PathAllowed` で振り分ける。外れたら `404 {"error":"notFound"}`。開けた経路と `/api/account/signout-everywhere`（POST）・`/api/demo/reset`（GET）は、この段階では 404 でよい。405 と `Allow` は Go と同じく効かせる。

- [x] **Step 1: テストを移す** — Go の `TestPathAllowed`・`TestCookieCacheSeconds`・`TestLocalLoginAllowed`・`TestUnknownAuthPathIsNotFound`・`TestLoginFromEnvProviders`（`config_test.go`・`paths_test.go`・`local_test.go`）
- [x] **Step 2: 落ちることを確かめる** → **Step 3: 実装** → **Step 4: 全部のテスト** → **Step 5: Commit** — `Rails の設定に typle-r のログインの環境変数を足し、/api/auth の開ける経路を決める`

### Task 2: `session_data`（Cookie のキャッシュ）と Cookie の書式

**手本:** Go の `session/cache.go`・`cookies.go`、`web/account.go` の `cachedUser`。

- fixture は Go のものをそのまま読む: `server/internal/session/testdata/compact-cache.json`。`encode` の出力がその値とバイト単位で一致すること。
- 署名の検証は、受けた JSON の `session` オブジェクトの生のバイト列で行う。
- `require_owner`（`/api/workspace`・`/api/workspace/records`）はキャッシュを読む。キャッシュが使えないときだけ行を読む（Go の `web/account.go`）。

- [x] **Step 1: テストを移す** — Go の `TestDecodeCacheReadsBetterAuthsValue`・`TestEncodeCacheRoundTrips`・`TestDecodeCacheRefuses`・`TestCookies`・`TestWorkspaceIsServedFromTheCookieCacheUntilItEnds`・`TestCookieCacheOfAnotherTokenIsIgnored`、`cache_test.go` の JS の書き方のテスト
- [x] **Step 2〜4** → **Step 5: Commit** — `Rails で Better Auth の Cookie のキャッシュ（session_data）を読み書きする`

### Task 3: 本文の読み方・Origin、`get-session` と `sign-out`

**手本:** Go の `web/auth_body.go`・`auth_getsession.go`・`auth_signout.go`、`store/auth.go` のセッションとユーザーの分。

- [x] **Step 1: テストを移す** — Go の `auth_getsession_test.go`・`auth_signout_test.go`・`body_test.go`、`store/auth_test.go` のセッションとユーザーの分
- [x] **Step 2〜4** → **Step 5: Commit** — `Rails で /api/auth/get-session と sign-out に答える`

### Task 4: 開発用とデモのログイン、レート制限

**手本:** Go の `auth_login.go`・`auth_local.go`・`auth_demo.go`・`auth/ratelimit.go`・`auth/local.go`。

- デモのログインは、ユーザーを初めて作ったときにデモの見本を書く（Task 5 でつなぐ。ここでは呼ぶ口だけ）。
- レート制限は `NODE_ENV=production` のときだけ。`Mutex` で守る。

- [x] **Step 1: テストを移す** — Go の `auth_login_test.go`・`auth_ratelimit_test.go`・`auth/ratelimit_test.go`・`auth/local_test.go`
- [x] **Step 2〜4** → **Step 5: Commit** — `Rails で開発用とデモのログインに答え、Better Auth と同じ規則でレート制限する`

### Task 5: すべての端末からのログアウトと、デモのリセット

**手本:** Go の `signout_everywhere.go`・`demo_reset.go`・`workspace/demo.go`。

- デモの見本の fixture は Go のもの: `server/internal/workspace/testdata/demo-workspace.json`（固定の `now` = `2026-11-25T03:00:00Z`）。
- 公式パックをフォローする処理は、今の `Typle::FollowedPacks`・`WordPacks` を使う。保存は今の `Typle::WorkspaceStore` の revision の仕組みを使う。

- [x] **Step 1: テストを移す** — Go の `signout_everywhere_test.go`・`demo_reset_test.go`・`TestDemoWorkspaceMatchesTypleR`・`TestDemoWeekStart`
- [x] **Step 2〜4** → **Step 5: Commit** — `Rails ですべての端末からのログアウトと、デモアカウントのリセットに答える`

### Task 6: ログインの開始（`sign-in/social`）

**手本:** Go の `auth_social.go`・`auth/state.go`・`social.go`・`oidc.go` のディスカバリー。

- [x] **Step 1: テストを移す** — Go の `auth_social_test.go`・`auth/state_test.go`・`auth/social_test.go`・`relogin_test.go`・`oidc_test.go` のディスカバリーの分
- [x] **Step 2〜4** → **Step 5: Commit** — `Rails で GitHub と Sparklingstadt ID のログインを始める`

### Task 7: ログインの戻り（`callback/github`・`callback/sid`）

**手本:** Go の `auth_callback.go`・`auth/callback.go`・`github.go`・`sid.go`・`users.go`・`oidc.go`。

- [x] **Step 1: テストを移す** — Go の `auth_callback_test.go`・`auth/callback_test.go`・`github_test.go`・`sid_test.go`・`oidc_test.go` の残り（`jwt_helpers_test.go` にあたる鍵と署名の補助も）
- [x] **Step 2〜4** → **Step 5: Commit** — `Rails で GitHub と Sparklingstadt ID のログインの戻りに答える`

### Task 8: E2E を全部通し、CI と文書を足す

- `e2e/backends.cjs` に `rails` の行（ポート 3110、`bin/rails server -b 127.0.0.1 -p 3110`、cwd `rails/`、`TYPLE_BACKEND_COMPARE=1`）。
- [ ] **Step 1: E2E を全部走らせる** — `e2e/run.sh rails <typle-r>`。落ちたら、その経路のテストに落ちる例を足してから直す。
- [ ] **Step 2: CI** — `.github/workflows/ci.yml` に `e2e-rails`（`e2e-go` と同じ形）。
- [ ] **Step 3: 文書** — `rails/README.md`・ルートの `README.md`・`docs/better-auth-contract.md` に「Rails で引っかかったところ」。
- [ ] **Step 4: 全部のテスト** → **Step 5: Commit** — `Rails で typle-r の E2E を全部通し、CI と文書を足す`
