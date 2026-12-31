# typle-backends

[Typle](https://github.com/Sparklingstadt/typle-r)（タイピングアプリ）の API を、Go・Kotlin・Rails・Laravel で実装し直したものです。Next.js の Route Handler と Better Auth が受けている `/api/*` を、ほかの言語のバックエンドで置き換えられることを確かめる教材です。始まりは、同じ API を4つの実装で書いて Next.js と速さを比べる比較でした（[計測](#計測)）。

- Go・Kotlin・Rails は `/api/*` の全部の経路（ログインを含む）に答えます。ページは Next.js のまま、`/api/*` だけをそのどれかに向けて、typle-r 自身の Playwright の E2E が全部通ることを確かめています（[e2e/README.md](e2e/README.md)）。
- Laravel は、まだ `/api/health`・`/api/workspace`・`/api/workspace/records` だけです。Go・Kotlin・Rails と同じところまで広げるときは、[docs/better-auth-contract.md](docs/better-auth-contract.md) に Better Auth に合わせる細部をまとめてあります。

本番で動いているのは typle-r の Next.js だけです。ここにある実装は、本番のバックエンドではありません。

| 実装 | 場所 | 動かす場所 |
|---|---|---|
| Next.js（Route Handler） | [typle-r](https://github.com/Sparklingstadt/typle-r) の `src/app/api`・`src/server` | Vercel |
| Go | `server/`・`api/go.go`・`go.mod` | Vercel の Go 関数。手元では `go run ./server/cmd/typle-web` |
| Kotlin（Ktor、JDK 21） | `kotlin/`（[README](kotlin/README.md)） | Google Cloud Run |
| Rails（Ruby 3.4.13・Rails 8.1） | `rails/`（[README](rails/README.md)） | Google Cloud Run |
| Laravel（PHP 8.4・Laravel 13、Octane と FrankenPHP） | `laravel/`（[README](laravel/README.md)） | Google Cloud Run |

## 実装している API

| パス | メソッド | 内容 | 実装 |
|---|---|---|---|
| `/api/health` | GET | DB につながるか | 4つとも |
| `/api/workspace` | GET・PUT | アカウントの単語リスト・パック・端末の読み込みと、`revision` による保存 | 4つとも |
| `/api/workspace/records` | POST・DELETE | 練習の記録を1件ずつ足す・消す | 4つとも |
| `/api/auth/get-session` | GET | 今のセッション（Cookie のキャッシュ `session_data` を含む） | Go・Kotlin・Rails |
| `/api/auth/sign-out` | POST | ログアウト | Go・Kotlin・Rails |
| `/api/auth/sign-in/social` | POST | GitHub のログインを始める | Go・Kotlin・Rails |
| `/api/auth/callback/github` | GET | ログインの戻り（ユーザーとセッションを作る） | Go・Kotlin・Rails |
| `/api/auth/sign-in/demo`・`/api/auth/sign-in/local` | POST | デモアカウントと、手元の開発用のログイン（設定があるときだけ） | Go・Kotlin・Rails |
| `/api/auth/sign-up/email`・`sign-in/email`・`send-verification-email`・`confirm-email`・`request-password-reset`・`reset-password`・`change-password` | POST | メールアドレスとパスワードのログイン（メールを送る設定があるときだけ） | Go・Kotlin・Rails |
| `/api/account/signout-everywhere` | POST | すべての端末からログアウト | Go・Kotlin・Rails |
| `/api/demo/reset` | GET | デモアカウントを見本に戻す（cron 用） | Go・Kotlin・Rails |
| `/api/account/weekly-report` | GET・PUT | 週間レポートのメールの設定（メールを送る設定があるときだけ。次の2つも同じ） | Go・Kotlin・Rails |
| `/api/weekly-report/send` | GET | 週間レポートのメールを送る（cron 用） | Go・Kotlin・Rails |
| `/api/unsubscribe` | GET・POST | 週間レポートのメールを止める（メールの `List-Unsubscribe`） | Go・Kotlin・Rails |

- Go・Kotlin: 上の全部です。`/api/auth/*` は Better Auth 1.7.28 が typle-r の設定（`src/server/betterAuth.ts`・`authPaths.ts`）で答えるとおりに、状態コード・本文・Cookie・DB の行までそろえています。それ以外の `/api/auth/*` は typle-r と同じく 404 です。細部は [docs/better-auth-contract.md](docs/better-auth-contract.md) にあります。Go と Kotlin で答えが違うのは主に、Better Auth のソースと Go が違うところ（Kotlin はソースに合わせた。同じ文書の「Go が Better Auth と違うところ」）と、GitHub の `/user` のリダイレクトを Kotlin が追わないことです（ほかに、Kotlin は ASCII でないホストを断ります。同じ文書の「Kotlin で引っかかったところ」）。
- Rails: Go・Kotlin と同じく上の全部です。Go を手本に移し、Better Auth のソースと Go が違うと分かったところは Better Auth に合わせました（[docs/better-auth-contract.md](docs/better-auth-contract.md) の「Rails で引っかかったところ」）。新しい gem は使わず、暗号は `openssl`、外への HTTP は `net/http` です。
- Laravel: `/api/health`・`/api/workspace`・`/api/workspace/records` だけです。ログインは Next.js が発行した Cookie を読むだけで、ログインの処理そのものはありません。

## 同じ動きにそろえる方法

- メールのログインと週間レポートは、typle-r 自身の関数の答えを書き出したもの（`tests/generated`。`scripts/make-email-fixtures.cjs` が作る）に、Go・Kotlin・Rails のテストで合わせます。パスワードのハッシュ、確認のリンクのトークン、時間帯と週の数え方、6つの言語のメールの本文（HTML はバイトまで）が入っています。
- どの実装も、同じ fixture（`tests/fixtures`）を読んで同じ答えを返すことを、それぞれのテストで確かめます。保存の衝突（409）、上限、不正な本文の断り方、記録の追加と削除のシナリオが入っています。
- Rails は Rails らしい書き方（ActiveRecord・コントローラー）で、Laravel は Laravel らしい書き方（Eloquent・コントローラー・ミドルウェア）で書きつつ、どちらも DB に流す文の数と種類を Next.js と同じにしています。
- JSON としての値はどれも同じですが、バイトの細部は違うことがあります（Go は保存された値をそのまま返すので、`2.50` の末尾のゼロが残ります）。

## テスト

リポジトリのルートで走らせます。DB を使うテストは `TYPLE_TEST_DATABASE_URL` があるときだけ動き、なければ飛ばします。DB は、typle-r の表がある PostgreSQL です（typle-r で `npm run db:migrate` を流した DB）。テストはランダムな owner の行を足して、終わりに消します。

```bash
go vet ./... && go test ./...
```

```bash
docker run --rm -v "$PWD":/w -v typle-kotlin-gradle:/home/gradle/.gradle -w /w/kotlin gradle:8.14-jdk21 ./gradlew test --no-daemon
```

```bash
cd rails && bundle config set --local path vendor/bundle && bundle install && bin/rails test
```

```bash
docker build -f laravel/Dockerfile.test -t typle-laravel-test laravel
```

```bash
docker run --rm -v "$PWD":/w -w /w/laravel typle-laravel-test sh -c 'composer install -q && vendor/bin/phpunit'
```

```bash
node --test tests/*.test.cjs e2e/*.test.cjs
```

Go・Kotlin・Rails は、typle-r の Playwright の E2E でも確かめます。ページは typle-r の `next start`、`/api/*` は Go・Kotlin・Rails のどれかが答え、小さなプロキシがその2つを1つのオリジンにまとめます。typle-r のチェックアウト（`npm ci` 済み。ビルドがなければ `run.sh` が `npm run build` する）と、typle-r の表がある DB が要ります。Chromium を起こすので、macOS のサンドボックスの中では走りません。

```bash
DATABASE_URL=postgresql://... e2e/run.sh go <typle-r のチェックアウト>
DATABASE_URL=postgresql://... e2e/run.sh kotlin <typle-r のチェックアウト>   # Kotlin は Docker の中で動く（kotlin/README.md）
DATABASE_URL=postgresql://... e2e/run.sh rails <typle-r のチェックアウト>    # Rails は手元の Ruby で動く（rails/README.md）
```

2027-01-01 に、typle v2.81.0（`6e186eb`）に対して Go・Kotlin・Rails を CI（Linux）で走らせ、`screenshots.spec.ts`（Linux では飛ばす 47 件）を除く 356 件がどれも通ることを確かめました。

その前の版では、2026-12-24 に、typle v2.72.0（`8da56c8`）に対して Go・Kotlin・Rails を Linux で走らせ、`screenshots.spec.ts`（Linux では飛ばす 47 件）を除く 329 件がどれも通ることを確かめました（Go と Kotlin は、ロケールのせいで落ちた2件を直して単独で走らせ直した結果を含みます）。細かい結果は [e2e/README.md](e2e/README.md) の「v2.72.0 の結果」にあります。

さらに前の版では、2026-11-28 に Go で、2026-11-29 に Kotlin と Go で、typle-r v2.68.2 に対して 364 件すべてが通りました（macOS。`screenshots.spec.ts` を含む）。Rails も 2026-11-29 に 364 件すべてが通りました（macOS、4 workers）。仕組みと1つの spec だけを走らせる方法は [e2e/README.md](e2e/README.md) にあります。

2026-11-25 に、分けたあとのこのリポジトリで4つとも通ることを確かめています（DB あり。Kotlin 91件、Rails 101件）。2026-11-28 に v2.68.1 に合わせたあとも4つとも通っています。ただしこのときは DB なしで、DB を使うテスト（Kotlin 18件、Rails 13件）は飛ばしました。

## 実装が合わせている typle-r の版

| 実装 | 合わせている版 | ログインの読み方 |
|---|---|---|
| Go・Kotlin・Rails | v2.81.0 | Better Auth のセッション。Cookie `better-auth.session_token`（AUTH_URL が HTTPS なら `__Secure-` 付き）の署名を `BETTER_AUTH_SECRET` で確かめ、Cookie のキャッシュ `better-auth.session_data` が使えればそれを、なければ `typle_auth_sessions` の行を読む。ログインそのもの（セッションと Cookie を作る）もする |
| Laravel | v2.81.0（v2.68.1 から、Laravel が答える経路の動きは変わっていない） | Better Auth のセッション。Cookie `better-auth.session_token` の署名を確かめ、`typle_auth_sessions` の行を読む |

4つに共通の動き（v2.68.1 の `src/server/account.ts`・`workspace.ts` に合わせたもの。v2.81.0 までここは変わっていません）:

- 設定は `AUTH_URL`・`BETTER_AUTH_SECRET`・`DATABASE_URL`（または `POSTGRES_URL`）・`DEMO_LOGIN` です。Go・Kotlin・Rails はログインのために、typle-r と同じ `AUTH_GITHUB_ID`・`AUTH_GITHUB_SECRET`・`COOKIE_CACHE_SECONDS`・`CRON_SECRET`・`LOCAL_DEVELOPMENT_LOGIN`・`NODE_ENV` も読みます。`BETTER_AUTH_SECRET` がないと、ログインが要るリクエストは typle-r と同じく `503 databaseUnavailable` です。Go と Kotlin の `/api/auth` のレート制限は、Better Auth の既定どおり `NODE_ENV=production` のときだけ効きます。`NODE_ENV` を持たない Vercel の Go 関数や Cloud Run の Kotlin では制限しません。Go と Kotlin は OAuth のライブラリを使わず、標準ライブラリ（Kotlin は JDK）だけで書いています。
- メールアドレスとパスワードのログインと週間レポートは、typle-r と同じく `RESEND_API_KEY` と `TYPLE_MAIL_FROM` が両方あるときだけ働きます。なければその経路は `404` です。`TYPLE_RESEND_URL`（送り先の差し替え）と `TYPLE_MAIL_CAP_SCOPE`（1日の上限の数え方を分ける名前）はテスト用です。
- セッションの行がない・期限が切れている・署名が合わない Cookie は `401 loginRequired` です。typle-r と同じく、断るときに Cookie は消しません。
- Sparklingstadt ID（`sid`）のログインは、typle-r と同じく v2.72.0 でなくしました。`/api/auth/callback/sid` は `404`、`sign-in/social` の `sid` は `404 PROVIDER_NOT_FOUND` です。それまでに作られた `sid:` のアカウントのセッションは、期限が切れるまで読みます。
- 共有のデモアカウント（`demo:shared`）のセッションは、`DEMO_LOGIN=1` のときだけ通ります。
- typle-r は Cookie のキャッシュ（`session_data`、最大5分）でセッションの行を読まずに答えることがあります。Go・Kotlin・Rails は同じキャッシュを読むので、「すべての端末からログアウト」のあともキャッシュが切れるまでは typle-r と同じく通します。Laravel は毎回行を読むので、こちらのほうが早く断ります。
- Rails のセッションの文は ActiveRecord の `pick` なので、末尾に `LIMIT 1` が付きます（token は一意なので答えは同じ）。
- iPad・Mac アプリのトークン（`Authorization: Bearer`）は、typle-r と同じくもう読みません。書き込みにはいつも同じ Origin が要ります。

### typle-r と違う断り方（負荷への備え）

typle-r（Next.js）と同じ答えを返さないのは、次の入力だけです。どれも、1回のリクエストでサーバーの時間やメモリを使い切らせないためのものです。

- **同じ名前のリストやパックが大量にある保存**：名前の付け直し（`名前（2）`・`名前（3）`…）を 25 万回試したら、そこでやめて `400 listLimit` です。上限いっぱいの 150 リストが全部同じ名前でも約 1.1 万回なので、ふつうの保存は変わりません。重なりの確かめも、1つずつ比べるのをやめて集合で引きます（答えは同じです）。
- **フォロー中のパックが 1,000 を超える保存**：公式のリストを写す前に `400 followLimit` です（保存できる上限は 200 のままです）。
- **Kotlin の日付**：ISO でない形の日付は、128 文字を超えたら読まずに不正な日付として扱います。
- **Rails の本文**：2 MiB を超える本文は、Puma がアプリを呼ばずに `413 Payload Too Large`（テキスト）で断ります。1 MiB〜2 MiB は今までどおりアプリが `413 workspaceTooLarge` で答えます。
- **Laravel の本文**：1 MiB と1バイトまでしか読みません。答えは今までどおりです。
- **Go の時間切れ**：1つのリクエストの仕事（DB とログイン先への問い合わせ）は 30 秒で打ち切り、DB の失敗と同じ `503` で答えます。

DB の URL に `sslmode` がなく、ホストがこのマシン（`localhost`・`127.0.0.0/8`・`::1`）でないときは、4つとも `verify-full` でつなぎます。TLS のない手元の DB にコンテナからつなぐとき（`host.docker.internal` や別のコンテナ名）は、URL に `?sslmode=disable` を付けます。

## CI

GitHub Actions（`.github/workflows/ci.yml`）が、プルリクエストと `main` への push ごとに8つを確かめます。

- Go：`gofmt`・`go vet`・`go test`。DB は PostgreSQL 17 で、`db/migrations`（typle-r の写し）を `scripts/migrate-test-db.sh` で流して作ります（ジョブごとに1つ）。
- Node：`node --test tests/*.test.cjs e2e/*.test.cjs`。
- E2E（`e2e-go`）：typle-r を下の「typle-r からの写し」の commit で取ってきて、`npm ci`・`npx playwright install --with-deps chromium`・`npm run build` のあとで `e2e/run.sh go` を走らせます。DB は Go と同じく PostgreSQL 17 に `scripts/migrate-test-db.sh` で作ります。`screenshots.spec.ts` は macOS でしか合わないので、typle-r の CI と同じく Linux では飛ばします。
- E2E（`e2e-kotlin`）：`e2e-go` と同じ形で、`/api/*` を Kotlin に向けて `e2e/run.sh kotlin` を走らせます。Kotlin は `kotlin/Dockerfile` のコンテナーで、ランナーのネットワークをそのまま使います（`e2e/kotlin.sh`）。
- E2E（`e2e-rails`）：`e2e-go` と同じ形で、`/api/*` を Rails（`rails/` を production で、`e2e/backends.cjs`）に向けて `e2e/run.sh rails` を走らせます。
- Rails：`bin/rails test`。Kotlin：`./gradlew test`。どちらも Go と同じ DB で、DB を使うテストまで走らせます。
- Laravel：`laravel/Dockerfile.test` のイメージで `vendor/bin/phpunit`。同じく DB を使うテストまで走らせます。

手元で同じように確かめるときは、空の DB を作り、`scripts/migrate-test-db.sh <DB の URL>` のあとで `TYPLE_TEST_DATABASE_URL=<DB の URL>` を付けて各テストを走らせます。

`main` では、8つが全部通ったあとに `release` が GitHub Release を作ります（`scripts/release.sh`）。

- リリースの番号は、合わせている typle の番号（`TYPLE_VERSION`）です。同じ番号のリリースがもうあれば何もしないので、ここだけを直したときは新しいリリースはできません。
- `TYPLE_VERSION` のタグが指す typle の commit と、CI の E2E が使う commit が違えば、プルリクエストの `node` が失敗します。

## typle-r からの写し

テストとビルドが読むので、typle-r の次のファイルを同じ相対パスに写してあります。元は typle（元の typle-r）の `6e186eb`（v2.81.0）です。CI の E2E もこの commit の typle-r を使います。

| 場所 | 内容 |
|---|---|
| `db/migrations/` | DB の表を作るマイグレーション（CI の Go のテストが流す） |
| `tests/fixtures/` | 4つの実装が共通で読むテストデータ |
| `src/lib/packs/`（`samples.json`・`countries.json`・`commands/*.json`） | 公式の単語リスト |
| `src/messages/<言語>/`（`format.json`・`mail.json`・`weeklyReport.json`） | 既定の端末の名前と、メールの文（6つの言語） |
| `docs/api/workspace-records.openapi.json` | 記録の API の定義 |
| `scripts/records-rollback.sql` | Go のテストが流す SQL |

typle-r の側が変わったら、次で写し直します。`TYPLE_VERSION` も一緒に変わるので、`.github/workflows/ci.yml` の typle の commit（3か所）をそろえます。

```bash
scripts/sync-from-typle-r.sh <typle-r のチェックアウト>
```

Go は公式の単語リストの写しを自分でも持っています（`server/internal/workspace/packs/`）。`src/lib/packs` と違えば、`go test` の `TestPacksMatchApp` が失敗します。メールの文も同じで（`server/internal/mail/messages/`）、`TestMessagesMatchTheCopy` が確かめます。

`tests/generated` は写しではなく、typle-r の関数を走らせた結果です。メールの文や週間レポートの計算が変わったら、`npm ci` 済みのチェックアウトで作り直します。

```bash
TZ=UTC node scripts/make-email-fixtures.cjs <typle-r のチェックアウト>
```

## 計測

`scripts/bench-backends.cjs` が、同じリクエストを各実装へ順に送り、p50・p95・最大を出します。手順と計測の中身は [docs/backend-compare.md](docs/backend-compare.md) にあります。

**今の typle-r では、Vercel を経由する計測はできません。** typle-r は v2.60.5 で、リクエストヘッダー `x-typle-backend` で実装を振り分ける仕組みと、本番を Go に切り替える `TYPLE_BACKEND=go` を外しました。

- 今も測れるもの：Cloud Run のサービスへ直接送る `kotlin-direct`・`rails-direct`・`laravel-direct`（`--laravel <URL>`）。Laravel は typle-r の振り分けに入ったことがないので、直接送る形だけです。
- 測れないもの：`next`・`go`・`kotlin`・`rails`（どれも typle-r のデプロイを通る）。測るには、振り分けのある typle-r（v2.60.4 まで）のデプロイが要ります。
- `scripts/backendCompare.cjs` と [docs/backend-switch.md](docs/backend-switch.md) は、その振り分けの記録として残しています。

## 文書

| 文書 | 内容 |
|---|---|
| [docs/better-auth-contract.md](docs/better-auth-contract.md) | Better Auth に合わせる細部の覚え書き（経路ごとの答え・Cookie・DB の行・確かめること、Go と Kotlin で引っかかったところ、Go が Better Auth と違うところ）。Rails・Laravel を Go・Kotlin と同じところまで広げる人向け |
| [e2e/README.md](e2e/README.md) | typle-r の E2E を、プロキシの後ろの実装に向けて走らせる仕組み |
| [docs/backend-compare.md](docs/backend-compare.md) | 比較の仕組みと手順（typle-r の v2.60.4 までのもの） |
| [docs/backend-switch.md](docs/backend-switch.md) | 本番を Go に切り替える手順（同じく v2.60.4 まで） |
| [docs/superpowers/specs/](docs/superpowers/specs) | 比較、Rails の実装、Go で `/api/*` を全部置き換える設計 |
| [kotlin/README.md](kotlin/README.md)・[rails/README.md](rails/README.md)・[laravel/README.md](laravel/README.md) | それぞれの構成・テスト・Cloud Run へのデプロイ |

## 経緯

2026-11-25 に typle-r から分けました。`server/`・`api/`・`kotlin/`・`rails/` と比較の仕組みに触れたコミット（136件）の履歴を、そのまま持ってきています。コミットメッセージの PR 番号は、typle-r のものと分かるように `Sparklingstadt/typle-r#123` の形に書き換えました。

- Go は、typle-r の本番のバックエンドでした（v0.37.0〜v2.46.11）。v2.47.0 で Next.js に移したあと、v2.52.0 で比較用に戻したものです。
- Kotlin は v2.52.0、Rails は v2.57.0 で比較に加えました。
- Laravel は、分けたあとの 2026-11-28 に、typle-r v2.68.1 に合わせて足しました。
- 同じ 2026-11-28 に、Go を typle-r v2.68.2 の `/api/*` 全部（Better Auth のログインを含む）に広げ、typle-r の E2E が全部通るようにしました。目的も、比較から「置き換えられることを確かめる教材」に移しました。
- 2026-11-29 に、Kotlin も同じところまで広げ、typle-r の E2E が全部通るようにしました。
- 2026-12-24 に、typle v2.72.0 にそろえました。Go・Kotlin・Rails から Sparklingstadt ID のログインを外し、公式パックの写しを 72 から 80（リストは 272 から 320）に増やしました。
- 2027-01-01 に、typle v2.81.0 にそろえました。Go・Kotlin・Rails にメールアドレスとパスワードのログインと週間レポートのメールを足し、公式パックの写しを 81（リストは 323）に増やしました。

## ライセンス

コードは MIT ライセンスです（[LICENSE](LICENSE)）。公式の単語リストの写し（`src/lib/packs`・`server/internal/workspace/packs`）は対象外です。出典は typle-r の [docs/word-list-sources.md](https://github.com/Sparklingstadt/typle-r/blob/main/docs/word-list-sources.md) にあります。
