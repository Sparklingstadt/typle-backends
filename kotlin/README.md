# Kotlin のバックエンド

> typle-r から分けたリポジトリです。文中の `.env.local`・`db/`・`npm run verify`・`next.config.mjs` は [typle-r](https://github.com/Sparklingstadt/typle-r) のものです。`tests/fixtures` と `src/` は、このリポジトリにある写しを読みます（[README](../README.md) の「typle-r からの写し」）。

Kotlin（Ktor、JDK 21、ふつうの JVM）の HTTP サーバーです。typle-r v2.68.2 の `/api/*` の全部の経路（Better Auth のログインを含む）に、
Go（`server/`）と同じように答えます。ページは Next.js のまま `/api/*` だけを Kotlin に向けて、typle-r 自身の Playwright の E2E が
全部通ることを確かめています（下の「E2E」）。本番のバックエンドではありません。始まりは
`docs/superpowers/specs/2026-11-19-backend-compare-design.md` の速さの比較で、全部の経路に広げた設計は
`docs/superpowers/specs/2026-11-28-full-backend-replacement-design.md` です。

## 経路

| パス | メソッド | ほかのメソッド | 内容 |
|---|---|---|---|
| `/api/health` | GET、HEAD | `405`（`Allow: GET, HEAD`） | DB につながるか |
| `/api/workspace` | GET、HEAD、PUT | `405`（`Allow: GET, HEAD, PUT`） | ワークスペースの読み込みと、`revision` による保存 |
| `/api/workspace/records` | POST、DELETE | `405`（`Allow: POST, DELETE`） | 練習の記録を1件ずつ足す・消す |
| `/api/auth/get-session` | GET | `404` | 今のセッション（Cookie のキャッシュ `session_data` を含む） |
| `/api/auth/sign-out` | POST | `404` | ログアウト |
| `/api/auth/sign-in/social` | POST | `404` | GitHub・Sparklingstadt ID のログインを始める |
| `/api/auth/callback/github`・`/api/auth/callback/sid` | GET | `404` | ログインの戻り（ユーザーとセッションを作る） |
| `/api/auth/sign-in/local` | POST | `404` | 手元の開発用のログイン（`LOCAL_DEVELOPMENT_LOGIN` の条件を満たすときだけ。でなければ `404`） |
| `/api/auth/sign-in/demo` | POST | `404` | デモアカウントのログイン（`DEMO_LOGIN=1` のときだけ。でなければ `404`） |
| `/api/account/signout-everywhere` | POST | `405`（`Allow: POST`） | すべての端末からログアウト |
| `/api/demo/reset` | GET | `405`（`Allow: GET`） | デモアカウントを見本に戻す（cron 用） |

- `/api/auth/*` は Better Auth 1.7.28 が typle-r の設定（`src/server/betterAuth.ts`・`authPaths.ts`）で答えるとおりに、状態コード・本文・
  Cookie・DB の行までそろえています。ほかの `/api/auth/*` は typle-r と同じく `404 {"error":"notFound"}` です。細部は
  [docs/better-auth-contract.md](../docs/better-auth-contract.md) にあり、Go と Kotlin で違うところもそこに書いてあります。
- 環境変数 `TYPLE_BACKEND_COMPARE` が `1` でなければ、すべてのリクエストに `404 {"error":"notFound"}` を返します。
- どの答えにもヘッダー `x-typle-backend: kotlin` を付けます。`next.config.mjs` が付ける4つのセキュリティヘッダーと
  `/api` の CSP も同じものを付けます。
- 保存の計測（`typle_save_metrics`）は書きません。

## 外部のライブラリー

依存は Ktor（Netty）・HikariCP・PostgreSQL の JDBC・slf4j-simple だけで、ログインのために足したものはありません
（`build.gradle.kts`）。OAuth・OpenID Connect・JWT・JOSE のライブラリーは使わず、JDK だけで書いています。

- Cookie の署名と Cookie のキャッシュ: `javax.crypto.Mac`（HMAC-SHA256）と `MessageDigest.isEqual`。
- ID トークン: `java.security.Signature` の `SHA256withECDSAinP1363Format`（ES256。JWS の署名は DER でなく r‖s の 64 バイト）と
  `SHA256withRSA`（RS256、2048 ビット以上）。鍵は JWK から `ECPublicKeySpec`・`RSAPublicKeySpec` で作り、EC の点が P-256 の曲線の上にあるかも
  確かめます。鍵の選び方と確かめる項目は Better Auth の `verify-id-token.mjs` と jose に合わせています（`typle/auth/IdToken.kt`）。
- PKCE・state・ID: `SecureRandom` と `MessageDigest`（SHA-256）。
- プロバイダーへの要求: `java.net.http.HttpClient`（HTTP/1.1）。
- テストの偽の GitHub・Sparklingstadt ID: `com.sun.net.httpserver.HttpServer`。

## レート制限

`/api/auth/*` のレート制限は、Better Auth の既定どおり `NODE_ENV=production` のときだけ効きます（Go と同じ）。記憶はプロセスの中で、
規則・窓・クライアントのアドレスの読み方（`X-Forwarded-For` がちょうど1つの有効なアドレスのときだけ）は Better Auth と typle-r の
`customRules` のとおりです（`typle/auth/RateLimit.kt`。[docs/better-auth-contract.md](../docs/better-auth-contract.md) の「レート制限」）。
404 になる経路への要求も数に入ります。`NODE_ENV` を付けない Cloud Run のデプロイでは制限しません。

## コードの構成

```
kotlin/
  build.gradle.kts          Gradle（Kotlin DSL）。src/lib/packs と src/messages/ja/format.json をビルド時に resources へ写す
  Dockerfile                Cloud Run 用（gradle:8.14-jdk21 でビルドし、eclipse-temurin:21-jre で動かす。root ではなく
                            専用のユーザー（uid 10001）で動く）
  Dockerfile.dockerignore   ビルドのコンテキスト（リポジトリのルート）から、ビルドが読むものだけを通す
  src/main/kotlin/typle/
    Main.kt                 Ktor（Netty）。$PORT（既定 8080）で受ける
    lib/                    src/lib の移植: JSON（JSON.parse・JSON.stringify と同じ読み書き）、Date.parse、devices、
                            interests、wordLists、records、wordPacks、followedPacks、packs/catalog、workspaceRequest、
                            demoWorkspace（デモの見本）
    auth/                   ログインの中身（HTTP を知らない部分。Go の server/internal/auth・session に当たる）: 通す経路、
                            Cookie のキャッシュ、Origin と redirect の確かめ、レート制限、state、認可 URL、discovery、
                            ID トークン、GitHub と Sparklingstadt ID の token・ユーザー、ログインの戻りの細部
    server/                 経路（Go の server/internal/web に当たる）: Routes（振り分け）、AuthRoutes・AuthSession・AuthLogin・
                            AuthSocial・AuthCallback（/api/auth）、AccountApi（signout-everywhere）、DemoReset、Workspace、
                            Account（セッションの読み方）、AuthStore（Better Auth の行）、Database（HikariCP）、RecordStore
  src/test/kotlin/typle/    テスト。共通 fixture（../tests/fixtures）と Go の testdata をそのまま読む
```

公式パックのデータは手で写さず、Gradle の `copyAppData` が `../src/lib/packs`（`commands/manifest.json` の順）を
ビルドのたびに resources に写します。

## 環境変数

typle-r と同じ名前です。どれも起動時に1回だけ読みます（Next.js はリクエストごとに読む）。

| 名前 | 内容 |
|---|---|
| `TYPLE_BACKEND_COMPARE` | `1` のときだけ答える。それ以外は全部 `404` |
| `DATABASE_URL` | Neon などの `postgres://` の URL（なければ `POSTGRES_URL`）。JDBC の URL に直して使う。`sslmode` の扱いは下の「DB の接続」 |
| `AUTH_URL` | 自分のオリジン（Origin の確かめ・既定の callbackURL・エラーページ）。`https` なら Cookie の名前に `__Secure-` が付く。http(s) の URL でなければ、データの経路は `503 authUnavailable`、`/api/auth/*` の通す経路は本文なしの `500`（typle-r では Better Auth が起きない） |
| `BETTER_AUTH_SECRET` | Next.js と同じ値（前後の空白は除く）。Cookie・Cookie のキャッシュ・state の署名。なければログインのいるデータの経路は `503 databaseUnavailable`、`/api/auth/*` の通す経路は本文なしの `500` |
| `COOKIE_CACHE_SECONDS` | Cookie のキャッシュの長さ。1〜300 の整数だけを受け、それ以外は 300 |
| `AUTH_GITHUB_ID`・`AUTH_GITHUB_SECRET` | GitHub のログイン。両方あるときだけ |
| `AUTH_SID_ISSUER`・`AUTH_SID_ID`・`AUTH_SID_SECRET` | Sparklingstadt ID（OpenID Connect）のログイン。3つともあるときだけ。discovery は最初に使うときに読み、読めたものはプロセスの間覚える |
| `DEMO_LOGIN` | ちょうど `1` のときだけ、デモのログインと `/api/demo/reset` が働き、共有のデモアカウント（`demo:shared`）のセッションを通す |
| `LOCAL_DEVELOPMENT_LOGIN`・`LOCAL_DEVELOPMENT_LAN_HOST`・`VERCEL` | 手元の開発用ログイン。`LOCAL_DEVELOPMENT_LOGIN=1` で、`VERCEL=1` でなく、`AUTH_URL` が `http` の loopback（か `LOCAL_DEVELOPMENT_LAN_HOST` と同じ私的な IPv4）のときだけ |
| `CRON_SECRET` | `/api/demo/reset` の `Authorization: Bearer` |
| `NODE_ENV` | `production` のときだけ `/api/auth` のレート制限が効く。`development`・`test` ではセッションの行の `ip_address` を `127.0.0.1` にする |
| `PORT` | 受けるポート。Cloud Run が付ける。既定は `8080` |

セッションは typle-r の `auth.api.getSession` と同じように読みます: Cookie `better-auth.session_token` の値を URL デコードし（できなければ
そのまま）、最後の `.` の前をトークン、後ろを署名（`BETTER_AUTH_SECRET` によるトークンの HMAC-SHA256 の標準 base64）として確かめます。
同じトークンの Cookie のキャッシュ `better-auth.session_data`（compact）が使えればそれを、なければ `typle_auth_sessions` の期限の
切れていない行とその `typle_auth_users` の行を読みます。そのため、すべての端末からログアウトしたあとも、ほかの端末はキャッシュが
切れるまで（最大 `COOKIE_CACHE_SECONDS`）typle-r と同じく通ります（`/api/account/signout-everywhere` 自身は行を読みます）。
iPad・Mac アプリの Bearer トークンはなくなったので、`Authorization` ヘッダーは読まず、書き込みはいつも `Origin` が `AUTH_URL` と
同じでなければなりません。

DB の接続プールは Next.js（`src/server/database.ts`）にそろえています: 最大 5 本、使わない接続は 30 秒で閉じる、接続と
各クエリは 5 秒で諦める、TCP keep-alive。

DB の接続（`sslmode`）:

- `sslmode=require`（Neon の URL）は node-postgres（pg 8）と同じく `verify-full` として扱い、JVM の信頼するルート証明書で
  サーバーを確かめます。
- `sslmode` がない（または空の）URL も、`verify-full` で確かめます。URL に書き忘れただけで、パスワードとデータが暗号化
  されずに流れないようにするためです。ホストがこのマシン（`localhost`、`127.0.0.0/8`、`::1`）のときだけは、TLS なし
  （`sslmode=disable`）でつなぎます。
- TLS のないほかのホスト（Docker の `host.docker.internal` や別のコンテナーの PostgreSQL）につなぐときは、URL に
  `sslmode=disable` をはっきり書きます。書いてあれば、そのとおり TLS なしでつなぎます。
- 読めない URL は、URL（パスワードを含む）を出さない決まった文のエラーにします。ログには URL が残りません。

## テスト

Java はいりません。Docker の中で動かします。`../tests/fixtures`・`../src` と Go の testdata（`server/internal/session/testdata`・
`server/internal/workspace/testdata`）を読むので、リポジトリ全体をマウントします。リポジトリのルートで:

```bash
docker run --rm -v "$PWD":/w -v typle-kotlin-gradle:/home/gradle/.gradle -w /w/kotlin gradle:8.14-jdk21 ./gradlew test --no-daemon
```

DB を使うテスト（`tests/fixtures/workspace-writes.json`・`record-writes.json` のシナリオ、保存の衝突、Better Auth の行、ログイン、
デモのリセットなど）は、`TYPLE_TEST_DATABASE_URL` があるときだけ動き、なければ skip されます。DB は typle-r の表がある PostgreSQL です
（新しい DB なら `scripts/migrate-test-db.sh <URL>`）。コンテナーの中から見えるように `127.0.0.1` を `host.docker.internal` に変え、このマシンでは
ないホストになるので `sslmode=disable` を足して渡します（上の「DB の接続」）。テストはランダムな owner で行（`typle_auth_users`・`typle_auth_sessions` なども）を足し、終わったら消します。

```bash
docker run --rm -e TYPLE_TEST_DATABASE_URL='postgresql://postgres:postgres@host.docker.internal:55450/typle_e2e?sslmode=disable' \
  -v "$PWD":/w -v typle-kotlin-gradle:/home/gradle/.gradle -w /w/kotlin gradle:8.14-jdk21 ./gradlew test --rerun --no-daemon
# 1つのクラスだけ: … ./gradlew test --no-daemon --tests 'typle.AuthCallbackTest'
```

Go のテスト（`server/internal/web/auth_*_test.go` など）が受け入れの一覧で、Kotlin のテストはその例を同じ形で写しています。
ログインの戻りのテストは、`HttpServer` で立てた偽の GitHub と Sparklingstadt ID（discovery・token・鍵の集まり・ID トークン）に向けます。

CI（`.github/workflows/ci.yml` の `kotlin`）は JDK 21 と PostgreSQL 17 で、DB を使うテストまで走らせます。

## E2E

typle-r の Playwright の E2E を、`/api/*` を Kotlin に向けて走らせます（仕組みは [e2e/README.md](../e2e/README.md)）。

```bash
DATABASE_URL=postgresql://postgres:postgres@127.0.0.1:55450/typle_e2e e2e/run.sh kotlin <typle-r のチェックアウト>
```

- `e2e/kotlin.sh` が `kotlin/Dockerfile` でイメージを作り、コンテナー `typle-e2e-kotlin` を立てて `127.0.0.1:3111` で答えさせます。
  ほかのプロセスが 3111 を使っていれば `TYPLE_E2E_KOTLIN_PORT=3121` のように変えられます。止めるとコンテナーは消えます。
- コンテナーは、ホストの PostgreSQL と、ホストのループバック（`127.0.0.1:3197`）だけで受ける偽の Sparklingstadt ID に届かなければ
  なりません。Linux の Docker（CI）では `--network host` でそのまま届きます。Docker Desktop（macOS）では `--network host` が VM の
  ネットワークでホストのループバックに届かないので、DB の URL を `host.docker.internal` に変え、偽の ID にはコンテナーの中の転送役
  `e2e/Forward.java`（`127.0.0.1:3197` で受けて `host.docker.internal:3197` へつなぐ小さな TCP の転送）で届かせます。アプリには E2E の
  ためのコードを足していません。
- 2026-11-29 に、typle-r v2.68.2 に対して 364 件すべてが通りました（macOS、6 workers）。CI では `e2e-kotlin` が走らせます。

## ビルドと手元での実行

リポジトリのルートで（ビルドは `src/lib/packs` などを読むので、コンテキストはルートです）:

```bash
docker build -f kotlin/Dockerfile -t typle-kotlin .
URL=$(grep '^DATABASE_URL=' .env.local | cut -d= -f2- | tr -d '"' | sed 's/127.0.0.1/host.docker.internal/')
case "$URL" in *\?*) URL="$URL&sslmode=disable" ;; *) URL="$URL?sslmode=disable" ;; esac
docker run --rm -p 8080:8080 -e TYPLE_BACKEND_COMPARE=1 -e DATABASE_URL="$URL" \
  -e BETTER_AUTH_SECRET="$(grep '^BETTER_AUTH_SECRET=' .env.local | cut -d= -f2- | tr -d '"')" -e AUTH_URL=http://localhost:3000 typle-kotlin
curl -i http://localhost:8080/api/health
```

## Cloud Run へのデプロイ（ユーザーの Mac から）

クラウドのセッションには資格情報がないので、`gcloud` で手で行います。`PROJECT_ID` と `REGION` は置き換えてください。

**リージョン**: Neon の DB に一番近いところにします（例: Neon が `aws-ap-southeast-1`（シンガポール）なら
`asia-southeast1`、`aws-us-east-1`（バージニア）なら `us-east4`）。Neon のコンソールで DB のリージョンを確かめ、
Vercel の関数のリージョン（プロジェクトの Settings → Functions）も同じくらい近いかを確かめて、計測の結果と一緒に
書き残してください。

```bash
PROJECT_ID=your-project
REGION=asia-southeast1   # ← Neon の DB に一番近いリージョンを選ぶ
gcloud config set project "$PROJECT_ID"
gcloud services enable run.googleapis.com artifactregistry.googleapis.com secretmanager.googleapis.com

# イメージの置き場所（初回だけ）
gcloud artifacts repositories create typle --repository-format=docker --location="$REGION"
gcloud auth configure-docker "$REGION-docker.pkg.dev"

# Cloud Run は amd64 で動くので、Apple シリコンの Mac では --platform を付けてビルドする（リポジトリのルートで）
IMAGE="$REGION-docker.pkg.dev/$PROJECT_ID/typle/typle-kotlin:$(git rev-parse --short HEAD)"
docker buildx build --platform linux/amd64 -f kotlin/Dockerfile -t "$IMAGE" --push .

# 秘密の値は Secret Manager に置く（初回だけ。値は標準入力から渡し、履歴に残さない）
printf '%s' "$BETTER_AUTH_SECRET_VALUE" | gcloud secrets create typle-auth-secret --data-file=-
printf '%s' "$DATABASE_URL_VALUE" | gcloud secrets create typle-database-url --data-file=-
PROJECT_NUMBER=$(gcloud projects describe "$PROJECT_ID" --format='value(projectNumber)')
for s in typle-auth-secret typle-database-url; do
  gcloud secrets add-iam-policy-binding "$s" \
    --member="serviceAccount:$PROJECT_NUMBER-compute@developer.gserviceaccount.com" --role=roles/secretmanager.secretAccessor
done

gcloud run deploy typle-kotlin \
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

設定の意味（設計の「Kotlin のコード」の節のとおり）:

- `--cpu=1 --memory=2Gi`: Vercel の関数の既定（Standard、1 vCPU・2 GB）に合わせる。
- `--min-instances=0`: 使わないときは 0 台。
- `--concurrency=80`: Cloud Run の既定。
- `--cpu-throttling`: CPU はリクエストの間だけ割り当てる。
- `--cpu-boost`: 起動時の CPU ブーストはオン。
- JVM には `-XX:MaxRAMPercentage=75` だけを付けています（`Dockerfile`）。GraalVM のネイティブイメージや CRaC は使いません。

上のコマンドは、速さの比較のときの形（Next.js が発行した Cookie を読むだけ）です。ログインまで Kotlin に答えさせるなら、
`AUTH_GITHUB_ID`・`AUTH_GITHUB_SECRET`・`AUTH_SID_*`・`CRON_SECRET` などの「環境変数」の表のものも足し（秘密の値は Secret Manager に）、
レート制限を効かせるなら `NODE_ENV=production` も足します。

デプロイの最後に出る URL（`https://typle-kotlin-….run.app`）を、Vercel の Preview 環境の `TYPLE_KOTLIN_URL` に入れます。
確かめるには:

```bash
curl -i "https://typle-kotlin-….run.app/api/health"   # 200 と x-typle-backend: kotlin
```

## 比較が終わったら止める・消す

公開 URL で受けているので、比較が終わったらすぐに止めます。動きは本番の API と同じで、ログインの Cookie がなければ
何も読めず書けませんが、置いたままにはしません。

```bash
# すぐに誰からも呼べなくする（サービスは残す）
gcloud run services remove-iam-policy-binding typle-kotlin --region="$REGION" \
  --member=allUsers --role=roles/run.invoker

# サービスごと消す
gcloud run services delete typle-kotlin --region="$REGION"

# イメージと秘密の値も消す
gcloud artifacts docker images delete "$REGION-docker.pkg.dev/$PROJECT_ID/typle/typle-kotlin" --delete-tags
gcloud secrets delete typle-auth-secret
gcloud secrets delete typle-database-url
```

Vercel の Preview 環境の `TYPLE_KOTLIN_URL` も消してください。

## Next.js と違うところ

答えはそろえていますが、次の点は JVM の上で同じにしきれないか、比較に関係しないので違います。

- `Date.parse` は ISO 8601 の形（日付だけは UTC、時刻があってオフセットがなければ UTC として読む。Cloud Run と Vercel は
  どちらも UTC）と、よく使われるいくつかの形（`2026-09-07 10:00:00`、`2026/09/07`、`Mon, 07 Sep 2026 10:00:00 GMT`、
  `Mon Sep 07 2026 10:00:00 GMT+0900 (JST)`、`Sep 7, 2026`）だけを読みます。V8 はもっと多くの形を読むので、珍しい形の
  日付は Next.js では通り、ここでは `invalidRecord` や `savedDataCorrupted` になることがあります。アプリは
  `toISOString()` の形しか送りません。ISO 8601 でない形は 128 文字（UTF-16 の単位）までしか読まず、それより長ければ
  読めない日付です（長い文字列で照合に時間をかけさせないため。正規表現も、長さに比例する時間で終わる形にしてあります）。
- ライブラリの直し（同じ名前に `（2）`、`（3）`… を付け直す）は、1回の直しで付け直しが 250,000 回を超えたら
  `400 listLimit` で断ります。保存できる数（150 リスト）のデータでは多くても数万回なので、ふつうのデータの答えは
  変わりません。超えるのはリストが数百以上あって名前や階層がそろって重なる本文だけで、リビジョンが古くても
  `409 conflict` ではなく `listLimit` になります（上限を確かめる前の直しに、数十秒の CPU を使わせないため）。
- `origin.followed` が `true` のパックが 1,000 を超えるライブラリは、公式パックのリストと単語を写す前に
  `followLimit` で断ります（保存の上限は 200 で、そちらは今までどおり後で確かめます）。Next.js では、カタログにない
  `catalogId` のパックは数えずに捨てるので、そういうパックだけが 1,000 を超える本文は通ります。
- `sslmode` のない DB の URL は、このマシンのホストでなければ `verify-full` でつなぎます（node-postgres は TLS なし）。
- `toLocaleLowerCase()` はロケールに依らない小文字化（`Locale.ROOT`）です。Node の既定のロケールでも、トルコ語など以外は
  同じ結果です。
- 4000 段より深く入れ子になった JSON の本文は、読めない本文として `400` にします。
- 失敗（`503`）は、Next.js と同じく標準エラーに書くだけです。
- 知らないパスには `404 {"error":"notFound"}` を返します（Next.js なら 404 のページ）。末尾の `/` の付いたパスを
  リダイレクトはしません。
- 本文は、ログインを確かめる前に最大 1 MiB + 1 バイトまで読みます（それより大きければ `413` と分かれば足りるため）。
  答えは同じです。
- HEAD の答えには `Content-Length: 0` が付きます。
- 設定（「環境変数」の表のもの）は起動時に1回だけ読みます（Next.js はリクエストごとに読む）。
- DB の URL の `channel_binding` は JDBC に渡しません。
- `/api/auth/*` の細部で Better Auth（と Go）と違うところは [docs/better-auth-contract.md](../docs/better-auth-contract.md) の
  「Kotlin で引っかかったところ」と「Go が Better Auth と違うところ」にあります。わざと違えたのは1つで、GitHub の `/user` が
  リダイレクトを返したときに追わずにログインを失敗にすること（Better Auth と Go は追う）です。
