# Rails のバックエンド

> typle-r から分けたリポジトリです。文中の `.env.local`・`db/`・`npm run verify`・`next.config.mjs` は [typle-r](https://github.com/Sparklingstadt/typle-r) のものです。`tests/fixtures` と `src/` は、このリポジトリにある写しを読みます（[README](../README.md) の「typle-r からの写し」）。

typle-r（v2.81.0）の `/api/*` を全部（ログインを含む）答える Rails（Ruby 3.4.13・Rails 8.1・Puma、YJIT オン）の API です。
始まりは `docs/superpowers/specs/2026-11-21-rails-backend-design.md` の速度比較で、`docs/superpowers/plans/2026-11-28-full-backend-replacement-rails.md`
で Go（`server/`）と同じところまで広げました。本番のバックエンドではありません。ページは typle-r の `next start` のまま、`/api/*` だけを
Rails に向けて、typle-r 自身の Playwright の E2E が通ることを確かめています（[e2e/README.md](../e2e/README.md)）。

| パス | メソッド | 内容 |
|---|---|---|
| `/api/health` | GET、HEAD（ほかは `405`、`Allow: GET, HEAD`） | DB につながるか |
| `/api/workspace` | GET、HEAD、PUT（ほかは `405`） | ワークスペースの読み込みと保存 |
| `/api/workspace/records` | POST、DELETE（ほかは `405`） | 練習の記録の追加と削除 |
| `/api/auth/get-session` | GET | 今のセッション（Cookie のキャッシュ `session_data` を含む） |
| `/api/auth/sign-out` | POST | ログアウト |
| `/api/auth/sign-in/social` | POST | GitHub のログインを始める |
| `/api/auth/callback/github` | GET | ログインの戻り |
| `/api/auth/sign-in/local`・`/api/auth/sign-in/demo` | POST | 開発用とデモのログイン（設定があるときだけ） |
| `/api/auth/sign-up/email`・`sign-in/email`・`send-verification-email`・`confirm-email`・`request-password-reset`・`reset-password`・`change-password` | POST | メールアドレスとパスワードのログイン（メールを送る設定があるときだけ） |
| `/api/account/signout-everywhere` | POST（ほかは `405`） | すべての端末からログアウト |
| `/api/demo/reset` | GET（ほかは `405`） | デモアカウントを見本に戻す（cron 用） |
| `/api/account/weekly-report` | GET、PUT（ほかは `405`） | 週間レポートのメールの設定 |
| `/api/weekly-report/send` | GET（ほかは `405`） | 週間レポートのメールを送る（cron 用） |
| `/api/unsubscribe` | GET、POST（ほかは `405`） | 週間レポートのメールを止める |

- `/api/auth/*` は Better Auth 1.7.28 が typle-r の設定で答えるとおりに、状態コード・本文・Cookie（名前・属性・順）・DB の行まで
  そろえています。それ以外の `/api/auth/*` は `404 {"error":"notFound"}`。細部は [docs/better-auth-contract.md](../docs/better-auth-contract.md) にあります。
- 環境変数 `TYPLE_BACKEND_COMPARE` が `1` でなければ、すべてのリクエストに `404 {"error":"notFound"}` を返します。
- どの答えにもヘッダー `x-typle-backend: rails` を付けます。`next.config.mjs` が付けるセキュリティヘッダーと `/api` の CSP も同じものを
  付けます。Rails が既定で付けるヘッダーと、`Vary: Accept` は付けません。
- ログインの読み方は Go と同じです。Cookie `better-auth.session_token`（`AUTH_URL` が `https` なら `__Secure-` 付き）の署名を
  `BETTER_AUTH_SECRET` で確かめ、同じ token の Cookie のキャッシュ（`better-auth.session_data`）が使えればそれを、なければ
  `typle_auth_sessions` と `typle_auth_users` を読みます。`/api/account/signout-everywhere` だけはいつも行を読みます。
  - 署名が合わない・Cookie がない・セッションの行がない・期限が切れているときは `401 loginRequired`。断るときに Cookie は消しません。
  - `BETTER_AUTH_SECRET` がない（空白だけも）ときは、ログインが要るリクエストは `503 databaseUnavailable`、`/api/auth/*` は本文なしの `500`。
  - 共有のデモアカウント（`demo:shared`）のセッションは、`DEMO_LOGIN=1` のときだけ通ります。
  - アプリのトークン（`Authorization: Bearer`）は読みません。書き込みにはいつも同じ `Origin` が要ります。
- 新しい gem は使いません。暗号（Cookie の署名、Cookie のキャッシュ、PKCE）は `openssl`、GitHub への
  HTTP は `net/http`（タイムアウトあり、リダイレクトは追わない、本文は 1 MiB まで）です。
- レート制限は Better Auth と同じく `NODE_ENV=production` のときだけ、プロセスの中で数えます（Puma のスレッドの間は `Mutex` で守る）。
  プロセスが複数あれば、それぞれで数えます。
- 保存の計測（`typle_save_metrics`）は書きません。表の形は Next.js（リポジトリの `db/`）のもので、Rails のマイグレーションは
  ありません。

## コードの構成

```
rails/
  config/routes.rb               経路と、405・404 の行き先（/api/auth/* は受けたままの経路で確かめる）
  config/database.yml            DB の URL と接続プール（Typle::DatabaseUrl が作る）
  config/puma.rb                 1 プロセス・5 スレッド、本文は 2 MiB まで
  app/middleware/typle/          比較モードのゲートと、すべての答えに付けるヘッダー（Rack のミドルウェア）
  app/controllers/               health・workspaces（show・update）・records（create・destroy）・accounts（すべての端末から
                                 ログアウト）・demo（リセット）と、共通の確認（ログイン・書き込みの Origin と Content-Type・本文）
  app/controllers/auth/          /api/auth/*: base（本文・Origin・CSRF・レート制限・Cookie・APIError の答え）、sessions
                                 （get-session・sign-out）、logins（local・demo）、social（ログインの開始）、callbacks（戻り）
  app/models/                    Workspace（typle_workspaces）・PracticeRecord（typle_records）・AuthSession・AuthUser・
                                 AuthAccount・AuthVerification（Better Auth の typle_auth_*）
  app/lib/typle/                 src/lib と src/server の移植: JS と同じ文字・日付・数・JSON（js.rb・js_date.rb・
                                 json_value.rb）、単語リスト・パック・記録・公式カタログの検査と変換、ログインの Cookie、
                                 保存（workspace_store.rb）、Better Auth の移植（cookie_cache.rb・auth_*.rb・oauth_state.rb・
                                 social.rb・github.rb・rate_limit.rb）、デモの見本（demo_*.rb）
  test/                          Minitest。共通 fixture（../tests/fixtures）をそのまま読む
  Dockerfile                     Cloud Run 用（リポジトリのルートをコンテキストにしてビルドする）。root ではないユーザー
                                 （`typle`、UID 10001）で動き、書けるのは `/app/tmp`・`/app/log`・`/tmp` だけ
```

公式パックのデータは写しを作らず、`../src/lib/packs` と `../src/messages` を読みます。Docker のイメージでは
それを `/app-data` に写し、`TYPLE_APP_DATA=/app-data` で読みます。

## 環境変数

| 名前 | 内容 |
|---|---|
| `TYPLE_BACKEND_COMPARE` | `1` のときだけ答える。それ以外は全部 `404` |
| `DATABASE_URL` | Neon などの `postgres://` の URL（なければ `POSTGRES_URL`） |
| `BETTER_AUTH_SECRET` | typle-r と同じ値（前後の空白は除く）。Better Auth の Cookie の署名を確かめる。なければログインが要るリクエストは `503 databaseUnavailable` |
| `AUTH_URL` | typle-r と同じ値。書き込みの `Origin` はこのオリジンと同じでなければならず、`https` なら Cookie の名前は `__Secure-better-auth.session_token`。http(s) の URL でなければ `503 authUnavailable` |
| `DEMO_LOGIN` | `1` のときだけ、共有のデモアカウント（`demo:shared`）のセッションを通し、`/api/auth/sign-in/demo` と `/api/demo/reset` を開ける |
| `COOKIE_CACHE_SECONDS` | Cookie のキャッシュの長さ。1〜300 の整数、それ以外は 300 |
| `AUTH_GITHUB_ID`・`AUTH_GITHUB_SECRET` | GitHub のログイン（両方あるときだけ） |
| `LOCAL_DEVELOPMENT_LOGIN`・`LOCAL_DEVELOPMENT_LAN_HOST`・`VERCEL` | 手元の開発用ログイン（typle-r と同じ条件） |
| `CRON_SECRET` | `/api/demo/reset` と `/api/weekly-report/send` の `Authorization: Bearer` |
| `RESEND_API_KEY`・`TYPLE_MAIL_FROM` | メールを送る Resend の鍵と差出人。両方あるときだけ、メールアドレスとパスワードのログインと週間レポートの経路が働く。なければ `404` |
| `TYPLE_RESEND_URL`・`TYPLE_MAIL_CAP_SCOPE` | テスト用。送り先の URL と、1日に送るメールの数え方を分ける名前 |
| `NODE_ENV` | `production` のときだけレート制限が効く。`development`・`test` ではクライアントのアドレスを `127.0.0.1` とみなす |
| `PORT` | 受けるポート。Cloud Run が付ける。イメージの既定は `8080` |
| `PGSSLROOTCERT` | `sslmode=verify-full` で使うルート証明書のファイル。既定は `/etc/ssl/certs/ca-certificates.crt`（イメージの中の場所） |
| `TYPLE_TEST_DATABASE_URL` | テストだけ。DB のテストの接続先 |

`AUTH_URL` と `BETTER_AUTH_SECRET` は、計測に使う Cookie を発行したデプロイの値にします。セッションの行はそのデプロイの DB に
あるので、`DATABASE_URL` も同じ DB にします。

DB の接続は Next.js（`src/server/database.ts`）にそろえています: 最大 5 本、使わない接続は 30 秒で閉じる、接続と各文は 5 秒で
諦める（`statement_timeout`）、TCP keep-alive。`sslmode=require`（Neon の URL）は node-postgres 8 と同じく `verify-full` と
して扱います。`database.yml` に `url:` を書いているので、Rails が `DATABASE_URL` をそのまま混ぜることはありません。

`sslmode` のない（空の）URL も `verify-full` にします（libpq の既定の `prefer` は証明書を確かめず、平文にも落ちるため）。
URL のホスト（`host`・`hostaddr` のパラメーターも）がすべて手元のもの（`localhost`、`127.0.0.0/8`、`::1`、unix ソケットの
パス、ホストなし）のときだけ、そのままにします。`sslmode=disable` と `allow` は書かれたとおりです。TLS のない手元以外の DB
（Docker の `host.docker.internal` など）につなぐときは、URL に `sslmode=disable` を書いてください。

DB に流す文の数と種類は Next.js と同じです（GET は2文、PUT は6文、記録の追加は8文など。
`test/integration/workspace_test.rb` が数えています）。ActiveRecord で書けないところ（`IS DISTINCT FROM` の upsert、
revision の数え上げ、advisory lock）は、モデルのメソッドの中の SQL です。

## テスト

手元の Ruby（3.4.13）で動かします。gem は `rails/vendor/bundle` に入れます（コミットしません）。

```bash
cd rails && bundle config set --local path vendor/bundle && bundle install
```

```bash
cd rails && bin/rails test
```

DB を使うテスト（`tests/fixtures/workspace-writes.json`・`record-writes.json` のシナリオ、保存の衝突、セッションの行の読み方、
文の数など）は、`TYPLE_TEST_DATABASE_URL` があるときだけ動き、なければ skip されます。手元の Docker の PostgreSQL を使うとき:

```bash
cd rails && TYPLE_TEST_DATABASE_URL=$(grep '^DATABASE_URL=' ../.env.local | cut -d= -f2- | tr -d '"') bin/rails test
```

テストはランダムな owner で行を足し、終わったら消します。`npm run verify` にはこのテストを入れていません（Kotlin と同じ）。
比較の作業をしたときは、上のコマンドを手で動かしてください。

Ruby がないときは Docker で動かせます（リポジトリのルートで）。

```bash
docker run --rm -v "$PWD":/w -w /w/rails -e BUNDLE_APP_CONFIG=/tmp/bundle-config -e BUNDLE_PATH=/tmp/bundle ruby:3.4.13 sh -c 'bundle install -j4 >/dev/null && bin/rails test'
```

## ビルドと手元での実行

リポジトリのルートで（イメージは `src/lib/packs` などを読むので、コンテキストはルートです）:

```bash
docker build -f rails/Dockerfile -t typle-rails .
```

`host.docker.internal` は手元のホストとは見なさないので、TLS のない手元の DB には `sslmode=disable` を付けます（URL にまだ
`?` がないとき）。

```bash
URL="$(grep '^DATABASE_URL=' .env.local | cut -d= -f2- | tr -d '"' | sed 's/127.0.0.1/host.docker.internal/')?sslmode=disable"
docker run --rm -p 8082:8080 -e TYPLE_BACKEND_COMPARE=1 -e DATABASE_URL="$URL" \
  -e BETTER_AUTH_SECRET="$(grep '^BETTER_AUTH_SECRET=' .env.local | cut -d= -f2- | tr -d '"')" -e AUTH_URL=http://localhost:3000 typle-rails
```

```bash
curl -i http://localhost:8082/api/health
```

## Cloud Run へのデプロイ（ユーザーの Mac から）

`kotlin/README.md` の「Cloud Run へのデプロイ」と同じ手順で、イメージとサービスの名前だけが違います。プロジェクト・リージョン・
Artifact Registry・Secret Manager の秘密（`typle-auth-secret`・`typle-database-url`）は Kotlin と共有できます。`typle-auth-secret`
の値は typle-r の `BETTER_AUTH_SECRET` にします（Rails はそれを `BETTER_AUTH_SECRET` として読みます）。

```bash
IMAGE="$REGION-docker.pkg.dev/$PROJECT_ID/typle/typle-rails:$(git rev-parse --short HEAD)"
docker buildx build --platform linux/amd64 -f rails/Dockerfile -t "$IMAGE" --push .
```

```bash
gcloud run deploy typle-rails \
  --image="$IMAGE" \
  --region="$REGION" \
  --cpu=1 --memory=2Gi \
  --min-instances=0 \
  --concurrency=80 \
  --cpu-throttling \
  --cpu-boost \
  --port=8080 \
  --set-secrets=BETTER_AUTH_SECRET=typle-auth-secret:latest,DATABASE_URL=typle-database-url:latest \
  --set-env-vars=TYPLE_BACKEND_COMPARE=1,AUTH_URL=https://typle.sparklingstadt.com \
  --allow-unauthenticated
```

設定は Kotlin と同じです（1 vCPU・2 GiB、最小 0 台、同時実行数 80、CPU はリクエストの間だけ、起動時の CPU ブーストあり）。
Puma は5スレッドなので、同時に6本目以降のリクエストは待ちます。計測は1本ずつ送るので、この差は数字に出ません。

デプロイの最後に出る URL（`https://typle-rails-….run.app`）を、Vercel の Preview 環境の `TYPLE_RAILS_URL` に入れます。

```bash
curl -i "https://typle-rails-….run.app/api/health"   # 200 と x-typle-backend: rails
```

## 比較が終わったら止める・消す

```bash
gcloud run services remove-iam-policy-binding typle-rails --region="$REGION" --member=allUsers --role=roles/run.invoker
```

```bash
gcloud run services delete typle-rails --region="$REGION"
```

```bash
gcloud artifacts docker images delete "$REGION-docker.pkg.dev/$PROJECT_ID/typle/typle-rails" --delete-tags
```

Vercel の Preview 環境の `TYPLE_RAILS_URL` も消してください。秘密の値は、Kotlin も消し終えたら消します（`kotlin/README.md`）。

## Next.js と違うところ

答えの状態コードと JSON の値はそろえていますが、次の点は違います。

- JSON の書き出しは `JSON.stringify` に合わせています（数は `Number#toString` と同じ形、`Infinity` などは `null`、整数の値
  `1500.0` は `1500`）。読み込みは Ruby の JSON で、`JSON.parse` と同じものを受け付け、同じキーはあとの値が勝ちます。
- 孤立サロゲート（`"\ud800"`）を含む JSON は、Ruby のパーサーが読めないので、本文なら `400 invalidWorkspace`（記録は
  `invalidRecord`）にします。Next.js は読めるので、ほかの検査で決まります（`listId` なら `404 recordListDeleted`、
  `recordId` なら `200`、ほかの人の `accountId` なら `401 loginAccountChanged`、lists の中なら `400 invalidWorkspace`）。
- `Date.parse` は Kotlin 版と同じく、ISO 8601 の形とよく使われるいくつかの形だけを読みます（`kotlin/README.md`）。
- `toLocaleLowerCase()` は Ruby の `downcase` です。
- 本文は UTF-8 として読み、壊れたバイトは `U+FFFD` にします（`TextDecoder` と、置き換えの単位が少し違うことがあります）。
- 失敗（`503`）は、Rails のログ（標準出力）に書くだけです。リクエストごとのログは書きません。
- 知らないパスには `404 {"error":"notFound"}` を返します（Next.js なら 404 のページ）。
- 本文が 2 MiB を超えるリクエストは、Puma がアプリを呼ばずに断ります（`config/puma.rb` の `http_content_length_limit`）。
  `Content-Length` が 2 MiB を超えていれば本文を読まずに、chunked ならチャンクの合計が 2 MiB を超えたところで、
  `413`・本文 `Payload Too Large`（テキスト、17 バイト）・`Connection: close` を返します。どのパスでも、ログインや `Origin` の
  確認より前で、`x-typle-backend` などのヘッダーも JSON の本文も付きません（Puma のログに1行出ます）。1 MiB を超えて 2 MiB
  までの本文は今までどおりアプリが読み、ほかの確認のあとで `413 {"error":"workspaceTooLarge"}` を返します。
- 保存されるライブラリの直し（同じ名前やレベルに `（2）`・`（3）`… を付ける）は、1回の直しで付け直しが 25 万回を超えたら
  `400 listLimit` で断ります。同じ名前のリストを数千個送る本文は、リストの数の上限（150）を確かめる前に長い時間がかかる
  ためです。上限の中のデータでは多くても数万回です。フォロー中のパック（`origin.followed` が `true`）が 1,000 個を超える
  ライブラリは、公式パックの単語を写す前に `400 followLimit` で断ります（カタログにないパックばかりでも断ります。Next.js なら
  そのパックを落として保存します）。
- 設定（読む環境変数の全部）は、値の組ごとに1回だけ読みます。
- Cookie のキャッシュが使えるときはセッションの行を読まないので、文の数は typle-r と同じく1文少なくなります。
- Better Auth のソースと Go が違うところは Better Auth に合わせました（[docs/better-auth-contract.md](../docs/better-auth-contract.md) の「Rails で引っかかったところ」）。
- セッションの行は `LIMIT 1` を付けて読みます（ActiveRecord の `pick`）。トークンは一意なので、答えは同じです。
- ヘッダーは Node と同じく1バイトを1文字（Latin-1）として読みます。`Content-Type` は Rails には見せず（ゲートが
  `application/octet-stream` に置き換える）、ハンドラーが自分で確かめます。Rails が本文をフォームとして読んだり、MIME 型として
  読めない値で断ったりしないためです。
- プロセスやつなぎ直した接続の最初のリクエストでは、Rails が表の列と索引を読み、接続の設定（`SET`）を流します。Next.js には
  ない仕事なので、`--warmup 0` のコールドスタートの数字にはこれが入ります。温めのあとの数字には入りません。
