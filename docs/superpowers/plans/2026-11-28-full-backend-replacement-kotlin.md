# 完全な置き換え（2）：Kotlin の実装 計画

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** typle-r の画面（`next start`）の `/api/*` を Kotlin の実装だけに答えさせ、typle-r の Playwright の E2E を全部通す。Go（計画 1）と同じことを Kotlin でする。

**Architecture:** Go の実装（`server/internal/{auth,session,web,store}`）を、そのまま Kotlin に移す。ふるまいの正は Better Auth 1.7.28 のソースだが、Go がそれを経路ごとに写し終えているので、**Go のコードとテストを移植の手本にし、Go のテストを Kotlin のテストとして移す**。細部は `docs/better-auth-contract.md` にある。E2E の仕組み（`e2e/`）は計画 1 のものをそのまま使い、`e2e/backends.cjs` に Kotlin の行を足す。

**Tech Stack:** Kotlin 2.1・JDK 21・Ktor 3.1（Netty）・HikariCP・PostgreSQL JDBC（今の `kotlin/build.gradle.kts`）。新しい依存は足さない。暗号は `java.security`・`javax.crypto`、HTTP のクライアントは `java.net.http.HttpClient`、テストの偽サーバーは `com.sun.net.httpserver.HttpServer`。

**Spec:** `docs/superpowers/specs/2026-11-28-full-backend-replacement-design.md`

**手本:** Go の実装と `docs/better-auth-contract.md`（ブランチ `full-backend-replacement`、PR #4）。この計画はそのブランチの上に積む（ブランチ `kotlin-full-backend`）。

## Global Constraints

- 合わせる typle-r は v2.68.2（`400c716a`）、Better Auth は 1.7.28。Go の実装と Kotlin の実装が違うときは、Better Auth のソース（`.superpowers/typle-r/node_modules/better-auth/dist`・`@better-auth/core/dist`）を正とし、Go のほうが違っていれば報告する（Go は直さない）。
- 経路ごとに、typle-r と同じ状態コード・同じ JSON の値・同じ Cookie（名前・属性）・同じ DB の結果で答える。バイト列はそろえなくてよい。ただし `session_data` の値は Better Auth とバイト単位で同じにする（Go と同じ fixture で確かめる）。
- typle-r のファイルも、Go のファイルも変えない（E2E の仕組みの `e2e/backends.cjs` と CI と文書は除く）。
- `/api/*` のすべての答えに、今の Kotlin の `securityHeaders` の5つと `x-typle-backend: kotlin` を付ける（`/api/auth/*` も）。`TYPLE_BACKEND_COMPARE` が `1` でなければ全部 `404` のまま。
- 開けていない `/api/auth/*` は `404 {"error":"notFound"}`。開けるのは Go と同じ7つ（`local` と `demo` は条件付き）。
- アカウントの行にプロバイダーのトークンを残さない。セッションは30日で延長しない。デモのセッションは2日。Cookie のキャッシュの窓は `COOKIE_CACHE_SECONDS`（1〜300 の整数、それ以外は 300）。
- 環境変数の名前は Go と同じ（`docs/better-auth-contract.md` の「設定」）。`TYPLE_BACKEND_COMPARE` と `PORT` は今までどおり。
- 新しい外部ライブラリーを足さない。ID トークンの検証（ES256・RS256）も JDK だけで書く。
- Kotlin のテストは Docker の中で走らせる（手元に Java がない）。DB のテストは `TYPLE_TEST_DATABASE_URL` があるときだけ動く。

## Review Focus

Go の計画の Review Focus 1〜5 と同じ（改ざんされた `session_data`、よそへ戻す `callbackURL`、`state` の確かめ方〔Cookie が通ったあとで行を消す。Go の計画の Review Focus 3〕、ID トークンの検証漏れ、DB が止まっているとき）。それぞれ、Go の同名のテストを移したものが Kotlin にあること。加えて:

6. **JVM の暗号の作法**: ES256 の署名は JWT では r‖s の 64 バイトなので、`SHA256withECDSAinP1363Format` で確かめる（DER の `SHA256withECDSA` に渡さない）。HMAC の比較は `MessageDigest.isEqual`。Task 3・8 にテストを置く。
7. **ブロッキングの I/O**: 外部への HTTP（GitHub・Sparklingstadt ID・JWKS）にはタイムアウトを付ける（ディスカバリー 10 秒、JWKS 5 秒、トークンと `/user` は 10 秒）。ハンドラーは今どおり `Dispatchers.IO` で動く。Task 7・8 にテストを置く。

---

## 動かし方（全タスク共通）

```bash
docker run --rm -v "$PWD":/w -v typle-kotlin-gradle:/home/gradle/.gradle -w /w/kotlin \
  -e TYPLE_TEST_DATABASE_URL=postgresql://postgres:postgres@host.docker.internal:55450/typle_e2e \
  gradle:8.14-jdk21 ./gradlew test --no-daemon
```

1つのテストクラスだけなら `./gradlew test --no-daemon --tests 'typle.AuthGetSessionTest'`。

## ファイルの構成

| Kotlin のファイル | 役目 | 手本（Go） |
|---|---|---|
| `kotlin/src/main/kotlin/typle/auth/Paths.kt` | 開ける経路、設定の型 | `auth/paths.go` |
| `kotlin/src/main/kotlin/typle/auth/CookieCache.kt` | `session_data` の作成と読み取り、Cookie の書式 | `session/cache.go`・`cookies.go` |
| `kotlin/src/main/kotlin/typle/auth/State.kt`・`Social.kt` | OAuth の状態、PKCE、認可の URL | `auth/state.go`・`social.go` |
| `kotlin/src/main/kotlin/typle/auth/Oidc.kt` | ディスカバリー、JWKS、ID トークンの検証 | `auth/oidc.go` |
| `kotlin/src/main/kotlin/typle/auth/Providers.kt` | GitHub と Sparklingstadt ID の戻り、ユーザーの作り方 | `auth/github.go`・`sid.go`・`users.go`・`callback.go` |
| `kotlin/src/main/kotlin/typle/auth/RateLimit.kt` | レート制限 | `auth/ratelimit.go` |
| `kotlin/src/main/kotlin/typle/server/AuthStore.kt` | ユーザー・アカウント・セッション・verification の読み書き | `store/auth.go` |
| `kotlin/src/main/kotlin/typle/server/AuthRoutes.kt` | `/api/auth/*` の振り分け、本文の読み方、Origin と CSRF | `web/web.go` の該当部分・`auth_body.go`・`auth_signout.go` の `checkOrigin` |
| `kotlin/src/main/kotlin/typle/server/AuthSession.kt` | `get-session`・`sign-out`・ログインの Cookie | `web/auth_getsession.go`・`auth_signout.go`・`auth_login.go` |
| `kotlin/src/main/kotlin/typle/server/AuthLogins.kt` | 開発用・デモ・ログインの開始・戻り | `web/auth_local.go`・`auth_demo.go`・`auth_social.go`・`auth_callback.go` |
| `kotlin/src/main/kotlin/typle/server/AccountRoutes.kt` | すべての端末からのログアウト、デモのリセット | `web/signout_everywhere.go`・`demo_reset.go` |
| `kotlin/src/main/kotlin/typle/lib/DemoWorkspace.kt` | デモの見本 | `workspace/demo.go` |
| `kotlin/src/test/kotlin/typle/Auth*Test.kt` | 移したテスト | 同名の Go のテスト |

ファイルの分け方は手本にすぎない。1 つのファイルが 500 行を大きく超えそうなら分けてよい。

---

### Task 1: E2E で Kotlin を動かし、落ちる E2E を一覧にする

**Files:**
- Modify: `e2e/backends.cjs`, `e2e/README.md`
- Create: `kotlin/Dockerfile.e2e`（あるいは今の `kotlin/Dockerfile` をそのまま使う。下を見る）

**Interfaces:**
- Produces: `e2e/run.sh kotlin <typle-r>` で、プロキシの後ろに Kotlin が立つ。

手元に Java がないので、Kotlin は Docker で動かす。

- `backends.cjs` の `kotlin` の行は、起動の前にイメージを作り、`docker run --rm --name typle-e2e-kotlin -p 127.0.0.1:3111:8080 …` で立てる（ポートは 3111。Go の 3110 と重ならない）。プロキシの `TYPLE_E2E_BACKEND_URL` はその行の `port` から取る（今の設定がそうなっていなければ、そうする）。
- コンテナーに渡す環境変数は Go と同じものに `TYPLE_BACKEND_COMPARE=1` を足す。`DATABASE_URL` の `127.0.0.1` は `host.docker.internal` に変える。
- Playwright が止めるときにコンテナーも止まること（`docker run` の前に `docker rm -f typle-e2e-kotlin` を流す。`--init` を付ける）。
- イメージは今の `kotlin/Dockerfile`（Cloud Run 用）で作れるならそれを使う。

- [ ] **Step 1: `backends.cjs` に Kotlin の行を足し、`e2e/run.sh kotlin` で起動だけを確かめる**（`/api/health` が 200）
- [ ] **Step 2: 全部を走らせ、落ちた spec とテストの名前を `e2e/README.md` の「Kotlin の出発点」に書く**（Chromium はサンドボックスの外で動かす）
- [ ] **Step 3: Commit** — `typle-r の E2E を Kotlin に向けて走らせる`

---

### Task 2: 設定と経路表

**手本:** Go Task 2（`auth/paths.go`・`web/config.go`・`web/web.go`）。

- `LoginSettings` に Go の `Login` と同じ項目を足す（`localLogin`・`github`・`sid`・`cronSecret`・`cookieCacheSeconds`・`nodeEnv`・`githubEndpoints`）。
- `Backend.route` で `/api/auth/` を `PathAllowed` で振り分ける。外れたら 404。開けた経路と `/api/account/signout-everywhere`（POST）・`/api/demo/reset`（GET）は、この段階では 404 でよい。405 と `Allow` は効かせる。

- [ ] **Step 1: テストを移す** — Go の `TestPathAllowed`・`TestCookieCacheSeconds`・`TestLocalLoginAllowed`・`TestUnknownAuthPathIsNotFound`・`TestLoginFromEnvProviders` を `AuthConfigTest.kt` に
- [ ] **Step 2: 落ちることを確かめる** → **Step 3: 実装** → **Step 4: 全部のテスト** → **Step 5: Commit** — `Kotlin の設定に typle-r のログインの環境変数を足し、/api/auth の開ける経路を決める`

---

### Task 3: `session_data`（Cookie のキャッシュ）と Cookie の書式

**手本:** Go Task 3（`session/cache.go`・`cookies.go`、`web/account.go` の `cachedUser`）。

- fixture は Go のものをそのまま読む: `server/internal/session/testdata/compact-cache.json`（`Fixtures.repository` から）。Kotlin の `encodeCache` の出力が、その値とバイト単位で一致すること。
- `JSON.stringify` と同じ書き方（` `・` ` をそのまま、制御文字は小文字の `\u00xx`）は、今の `typle.lib.JsonWriter` が持っているか確かめ、使えるなら使う。
- 署名の検証は、受けた JSON の `session` オブジェクトの生のバイト列で行う（`docs/better-auth-contract.md` の「compact のキャッシュ」）。
- `Account.signedIn` に `fresh` を足し、`/api/workspace` と `/api/workspace/records` はキャッシュを読む（`fresh = false`）。

- [ ] **Step 1: テストを移す** — Go の `TestDecodeCacheReadsBetterAuthsValue`・`TestEncodeCacheRoundTrips`・`TestDecodeCacheRefuses`・`TestCookies`・`TestWorkspaceIsServedFromTheCookieCacheUntilItEnds`・`TestCookieCacheOfAnotherTokenIsIgnored`
- [ ] **Step 2〜4** → **Step 5: Commit** — `Kotlin で Better Auth の Cookie のキャッシュ（session_data）を読み書きする`

---

### Task 4: 本文の読み方・Origin、`get-session` と `sign-out`

**手本:** Go Task 4 と、Go Task 7 で足した本文の共通処理（`web/auth_body.go`）。Kotlin では本文の処理を最初から入れる。

- Origin の確かめ方（`checkOrigin(force)`）、本文の読み方（JSON 以外は 415、壊れた JSON は 400、`callbackURL` などの信頼できないオリジンは 403）、`authAnswer` にあたる Cookie の集め方を `AuthRoutes.kt` に。
- `AuthStore.kt` に `findSession`・`deleteSession`・`deleteUserSessions`・`createSession`・`findUser`・`createUser`・`generateId`。
- エラーの JSON は `{"message":…,"code":…}`（Go と同じ順）。設定がないときは本文のない 500。

- [ ] **Step 1: テストを移す** — Go の `auth_getsession_test.go`・`auth_signout_test.go`・`body_test.go` のうち本文の共通処理の分、`store` の `auth_test.go` のうちセッションとユーザーの分
- [ ] **Step 2〜4** → **Step 5: Commit** — `Kotlin で /api/auth/get-session と sign-out に答える`

---

### Task 5: 開発用とデモのログイン、レート制限

**手本:** Go Task 5（`auth_login.go`・`auth_local.go`・`auth_demo.go`・`auth/ratelimit.go`、`formCsrf`）。

- デモのログインは、ユーザーを初めて作ったときに呼ぶ処理を受け取る（Go と同じ。Task 6 でデモのリセットにつなぐ）。
- レート制限は `NODE_ENV=production` のときだけ。数える鍵は `X-Forwarded-For` がちょうど1つの正しい IP のときだけそれ、ほかはパスごとの共有の箱。`ConcurrentHashMap` か `synchronized` で守る。

- [ ] **Step 1: テストを移す** — Go の `auth_login_test.go`・`auth_ratelimit_test.go`・`auth/ratelimit_test.go`・`auth/local_test.go`
- [ ] **Step 2〜4** → **Step 5: Commit** — `Kotlin で開発用とデモのログインに答え、Better Auth と同じ規則でレート制限する`

---

### Task 6: すべての端末からのログアウトと、デモのリセット

**手本:** Go Task 6（`signout_everywhere.go`・`demo_reset.go`・`workspace/demo.go`）。

- デモの見本の fixture は Go のものを読む: `server/internal/workspace/testdata/demo-workspace.json`（固定の `now` = `2026-11-25T03:00:00Z`）。
- 公式パックをフォローする処理（`followOfficialPack`）は、今の `typle.lib`（`WordPacks.kt`・`FollowedPacks.kt`）にあるものを使い、なければ Go の `workspace/demo.go` から移す。
- DB のテストで `demo:shared` を作るときは、デモのログインが作るのと同じ名前とアドレスにする（Go の Task 9 で直したこと）。

- [ ] **Step 1: テストを移す** — Go の `signout_everywhere_test.go`・`demo_reset_test.go`・`TestDemoWorkspaceMatchesTypleR`・`TestDemoWeekStart`
- [ ] **Step 2〜4** → **Step 5: Commit** — `Kotlin ですべての端末からのログアウトと、デモアカウントのリセットに答える`

---

### Task 7: ログインの開始（`sign-in/social`）

**手本:** Go Task 7（`auth_social.go`・`auth/state.go`・`social.go`・`oidc.go` のディスカバリー）と、その fix round（verification を作れないときは、本文も Cookie もない 500）。

- ディスカバリーは最初のログインのときに読み、プロセスの中に持つ。失敗は持たない。タイムアウト 10 秒。
- verification の行の JSON の鍵の順は Go の `StateData.MarshalJSON` と同じ。

- [ ] **Step 1: テストを移す** — Go の `auth_social_test.go`・`auth/state_test.go`・`auth/social_test.go`・`oidc_test.go` のディスカバリーの分（偽の Sparklingstadt ID は `HttpServer`）
- [ ] **Step 2〜4** → **Step 5: Commit** — `Kotlin で GitHub と Sparklingstadt ID のログインを始める`

---

### Task 8: ログインの戻り（`callback/github`・`callback/sid`）

**手本:** Go Task 8（`auth_callback.go`・`auth/callback.go`・`github.go`・`sid.go`・`users.go`・`oidc.go` の JWKS と `VerifyIDToken`）。

- 状態の確かめ方は Go と同じ（`docs/better-auth-contract.md`）: 行を読み、署名付きの `state` Cookie を確かめ、通ったあとで行を消す。
- ID トークンは ES256（`SHA256withECDSAinP1363Format`、P-256）と RS256（2048 ビット以上）だけ。`iss`・`aud`・`exp`・`nbf`・`iat`・`nonce` を Go と同じ許容（30 秒）で確かめる。
- トークンの交換と `/user` の要求は、リダイレクトを追わず、タイムアウト 10 秒、本文は 1 MiB まで。
- ユーザーとアカウントは1つのトランザクションで作る。トークンの列はすべて NULL。

- [ ] **Step 1: テストを移す** — Go の `auth_callback_test.go`・`auth/callback_test.go`・`github_test.go`・`sid_test.go`・`oidc_test.go` の `TestVerifyIDToken` ほか（`jwt_helpers_test.go` にあたる鍵と署名の補助も）
- [ ] **Step 2〜4** → **Step 5: Commit** — `Kotlin で GitHub と Sparklingstadt ID のログインの戻りに答える`

---

### Task 9: E2E を全部通し、CI と文書を足す

- [ ] **Step 1: E2E を全部走らせる** — `e2e/run.sh kotlin <typle-r>`。落ちたら、その経路のテストに落ちる例を足してから直す。不安定なテスト（単独で通る `welcome` の興味の保存のやり直し・`word-drag`・`word-editor`）は、単独で走らせた結果を添えて書く。
- [ ] **Step 2: CI** — `.github/workflows/ci.yml` に `e2e-kotlin` を足す。`e2e-go` と同じ形で、Kotlin のイメージを作ってから `e2e/run.sh kotlin`。
- [ ] **Step 3: 文書**
  - `kotlin/README.md`: 経路の表、環境変数、外部ライブラリーを使わないこと（JDK だけ）、レート制限の条件を書く。
  - ルートの `README.md`: 「実装している API」と版の表で、Kotlin を Go と同じ扱いにする。
  - `docs/better-auth-contract.md`: 「Kotlin で引っかかったところ」の節を足す。
- [ ] **Step 4: 全部のテスト** — Go・Node・Kotlin（DB あり）
- [ ] **Step 5: Commit** — `Kotlin で typle-r の E2E を全部通し、CI と文書を足す`
