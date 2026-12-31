# E2E: typle-r の Playwright を、プロキシの後ろの実装に向けて走らせる

typle-r 自身の E2E (`$TYPLE_R/tests/e2e`) を、`/api/*` だけ実装側に差し替えて走らせる仕組み。

```
ブラウザ -> プロキシ :3101 --/api, /api/*--> 実装 :3110 (backends.cjs)
                          \--それ以外-------> next start :3102
```

- `proxy.cjs`: 上の振り分けをするだけの小さなリバースプロキシ（Host はそのまま、リダイレクトは追わない、`X-Forwarded-For` がなければ足し、あればそのまま渡す。typle の E2E はこのヘッダーでテストごとにアドレスを分け、メールのログインの上限をそれで数えるので、プロキシのアドレスを後ろに足すと全部のテストが同じ上限を使ってしまう）。`proxy.test.cjs` が試す。Next.js と実装への接続は keep-alive で使い回す（`Connection`・`Keep-Alive` はプロキシ自身のものなので渡さない）。要求ごとに接続を作っていたころは、閉じた接続が TIME_WAIT としてプロキシの側に1回の実行で1万6千ほどたまり、速い Mac ではローカルのポートを使い切って `EADDRNOTAVAIL`・`net::ERR_ADDRESS_INVALID` で落ちる spec が出た（2026-11-29、Go でも Kotlin でも）。
- `backends.cjs`: 実装ごとの起動コマンドとポート（プロキシの行き先はこのポートから決まる）。今は `go`（3110）・`kotlin`（3111）・`rails`（3112、手元の Ruby で `bin/rails server` を production で立てる）。Laravel はその計画で足す。
- `kotlin.sh`: Kotlin の起動口。手元に JDK がないので、`kotlin/Dockerfile` でイメージを作り、コンテナー `typle-e2e-kotlin` を立てて `127.0.0.1:3111` で答えさせる（下の「Kotlin の起動」）。
- `teardown.cjs`: `backends.cjs` の行に `stop` があれば、それを流す（Kotlin のコンテナーを消す）。globalTeardown と `run.sh` の EXIT トラップが使う。
- `playwright.config.cjs`: typle-r の `playwright.config.ts` と同じ workers・timeout・expect・retries・env。`@playwright/test` は `$TYPLE_R` のものを使う。
- 偽の Resend（typle の `tests/e2e/fakeResend.cjs`、ポート 3198）も `playwright.config.cjs` が立てる。実装は `TYPLE_RESEND_URL` でそこへメールを送る。
- `run.sh`: 起動口。`.next-production/BUILD_ID` がなければ `npm run build` し、typle-r のチェックアウトを cwd にして Playwright を走らせる（spec が `package.json` を cwd から読むため）。

## 走らせ方

```sh
DATABASE_URL=postgresql://postgres:postgres@127.0.0.1:55450/typle_e2e \
  e2e/run.sh go /path/to/typle-r            # 第2引数（typle-r のチェックアウト）は必須
# 1つの spec だけ: e2e/run.sh go /path/to/typle-r tests/e2e/health.spec.ts
```

- `DATABASE_URL` の DB は typle-r のテーブルを作ってあること（新しい DB なら `scripts/migrate-test-db.sh "$DATABASE_URL"`）。
- `TYPLE_E2E_BACKEND` は `run.sh` の第1引数が入れる。`TYPLE_E2E_WORKERS` は typle-r と同じく workers を変える。
- Chromium を起こすので、macOS のサンドボックスの中では走らない（`mach_port_rendezvous ... Permission denied`）。

## Kotlin の起動

`e2e/run.sh kotlin <typle-r>` は `backends.cjs` の `kotlin` の行（`e2e/kotlin.sh`）を webServer として起こす。

- `docker build -f kotlin/Dockerfile`（ビルドの文脈はリポジトリのルート。2回目からはキャッシュで速い）→ `docker rm -f typle-e2e-kotlin` → `docker run --rm --init --name typle-e2e-kotlin …`。ネットワークは Docker によって2通り（下）。
- 環境変数は Go と同じもの（`playwright.config.cjs` の `appEnv` と `NODE_ENV=production`）に `TYPLE_BACKEND_COMPARE=1`（これがないと Kotlin は答えない）を足す。
- バックエンドは、ホストの PostgreSQL に届かなければならない。
  - Linux の Docker（GitHub Actions のランナー。`docker info` の OS が Docker Desktop でないとき）: `--network host -e PORT=<port>`。コンテナーはホストのネットワークをそのまま使うので、`DATABASE_URL` がそのまま届く。この道は手元では試せず、CI で走る。
  - Docker Desktop（macOS）: `-p 127.0.0.1:<port>:8080 --add-host=host.docker.internal:host-gateway`。`DATABASE_URL` の `@127.0.0.1` / `@localhost` は `@host.docker.internal` に書き換える。
- 止め方は三重: webServer の `gracefulShutdown`（SIGTERM。`exec docker run` が転送し、`--rm` でコンテナーが消える）、globalTeardown の `teardown.cjs`、`run.sh` の EXIT トラップ（起動に失敗して globalTeardown が走らないときや Ctrl-C も含む）。後ろ二つは `e2e/kotlin.sh stop`（`docker rm -f`）を流す。コンテナー名は `kotlin.sh` だけにある。走らせたあとの `docker ps` に残らないことを確かめてある。
- 初回はイメージのビルドがあるので、Kotlin の行だけ webServer の timeout を 600 秒にしてある（`startTimeout`）。
- ポート 3111 が別のプロセスで塞がっているときは `TYPLE_E2E_KOTLIN_PORT=3113` のように変えられる（プロキシの行き先とコンテナーの公開ポートが一緒に変わる）。

## v2.81.0 の結果

2027-01-01、typle v2.81.0（`6e186eb`）に対して、CI（`e2e-go`・`e2e-kotlin`・`e2e-rails`、Linux）で走らせた。403 件のうち 47 件は `screenshots.spec.ts` で、Linux では自分で skip する。残りの 356 件は、Go・Kotlin・Rails のどれでも1回で全部通った。

- 新しく入った `email-login.spec.ts`・`weekly-report.spec.ts` は、偽の Resend に届いたメールのリンクを開いて確かめる。

## v2.72.0 の結果

2026-12-24、typle v2.72.0（`8da56c8`）に対して、Linux（4 workers）で走らせた。376 件のうち 47 件は `screenshots.spec.ts` で、Linux では自分で skip する。残りは 329 件。

- Go・Kotlin: 327 件が通り、2 件が落ちた（下のロケール）。落ちた2件は、ロケールを直して単独で走らせると通った。
- Rails: 1回目は 326 件が通り、3 件が落ちた（ロケールの2件と、`list-labels.spec.ts` の「the pack editor chooses the category and tags …」。後ろのものはゲストの画面の選択欄が閉じたもので、走らせ直すと通った）。ロケールを直した2回目は 329 件すべてが通った。
- ロケール: どの実装でも `practice.spec.ts` の「word list CSV download and reimport …」の2件が落ちた。ロケールが UTF-8 でない環境では、Chromium が `中国語.csv` というファイル名を `download` にするため。`LANG=C.UTF-8` を付けると3つとも通る。
- Kotlin は、この環境に Docker がないので `e2e/kotlin.sh` を通さず、`./gradlew installDist` の起動スクリプトを直に走らせた。コンテナーで走らせるのは CI の `e2e-kotlin`。Rails は Ruby 3.3.6 で走らせた（`.ruby-version` の 3.4.13 は CI）。
- `sid-login.spec.ts` は、Sparklingstadt ID のログインと一緒に typle からなくなった。偽の ID サーバー（`fakeSid.cjs`）も、コンテナーの中の転送役（`Forward.java`）も、もう要らない。

## Go の結果（v2.68.2）

2026-11-28、typle-r v2.68.2（`400c716a`）に対して、Go（`/api/*` の全部の経路）で 364 件すべてが通った（macOS、6 workers、`screenshots.spec.ts` を含む）。下の出発点で落ちていた 40 件と走らなかった 8 件も含む。

- CI（`.github/workflows/ci.yml` の `e2e-go`）は、同じ commit の typle-r を取ってきて Linux で走らせる。`screenshots.spec.ts` は Linux では自分で skip する。
- 同じ DB を Go の DB テストと使い回すときの注意: `demo:shared` のユーザーがすでにあると、E2E のデモのログインはユーザーを作る道（と、そのときの見本の書き込み）を通らない。Go の `TestDemoReset` は、デモのログインが作るのと同じ行（名前「デモアカウント」、`demo:shared@users.invalid`）を入れる。作る道を確かめたいときは、走らせる前に `typle_auth_users`・`typle_workspaces`・`typle_records` の `demo:shared` の行を消す。

## Kotlin の結果（v2.68.2）

2026-11-29、typle-r v2.68.2（`400c716a`）に対して、Kotlin（`/api/*` の全部の経路）で 364 件すべてが通った（macOS、6 workers、`screenshots.spec.ts` を含む。`demo:shared` の行を消してから走らせ、デモのログインがユーザーを作る道を通る形で）。同じハーネスで Go も 364 件すべてが通った。

- 手元でポート 3111 が別のプロセスに塞がれていたので、`TYPLE_E2E_KOTLIN_PORT=3121` で走らせた。
- Kotlin の経路が typle-r と違うために落ちた spec はなかった。最初の2回の全体の実行で落ちたもの（`screenshots.spec.ts`・`welcome.spec.ts` などの 9〜16 件）は、どれも上のプロキシのポートの使い切り（`EADDRNOTAVAIL`・`net::ERR_ADDRESS_INVALID` と、その巻き添えの待ちの timeout）で、Go でも同じだけ落ちた。単独では通った。
- CI（`e2e-kotlin`）は `e2e-go` と同じ形で、Linux で走らせる。

## Rails の結果（v2.68.2）

2026-11-29、typle-r v2.68.2（`400c716a`）に対して、Rails（`/api/*` の全部の経路）で 364 件すべてが通った（macOS、`TYPLE_E2E_WORKERS=4`、`screenshots.spec.ts` を含む）。

```sh
DATABASE_URL=postgresql://postgres:postgres@127.0.0.1:55450/typle_rails_e2e e2e/run.sh rails /path/to/typle-r
```

- Rails は手元の Ruby（`rails/.ruby-version`）で、`rails/vendor/bundle` の gem を使って立てる（先に `cd rails && bundle install`）。`RAILS_ENV=production`・`TYPLE_BACKEND_COMPARE=1` を付け、ポートは `TYPLE_E2E_RAILS_PORT`（既定 3112）。
- 既定の 6 workers では、ほかの重い仕事と重なった Mac で 359〜361 件になった。落ちたのは毎回別のテスト（`screenshots`・`welcome`・`theme`）で、どれもページの表示を 15 秒待って切れたもの（`/api` の答えではない）。落ちた spec だけを走らせると全部通った。

## Go の出発点

typle-r v2.68.2、Go はこの計画の前（`/api/auth/*` などが未実装）。364 件のうち 316 件が通り、40 件が落ち、8 件は走らなかった（serial の後続）。
落ちたものは、ログイン・セッション・デモのどれかが要る spec と、サインイン状態や `get-session` に画面が依るスクリーンショット。

- account-saves.spec.ts
  - a signed-in user creates and renames a list, practises it and deletes the record, all saved to the account
  - a save refused because another screen saved first says so, keeps the draft, and goes through when sent again
  - an open screen shows itself signed out once the login was ended on another device
- account.spec.ts
  - user menu signs out and returns to home
  - a failed sign-out keeps the user signed in and says so
  - switching account refreshes the workspace without exposing the previous list
  - a failed session check keeps the signed-in user and the cloud lists
  - the first session check is tried again until it answers
  - a session check that hangs gives way to the next one
- aria-snapshots.spec.ts（signed in）
  - the top bar says the data is saved to the account, and the menu names the user
  - home tells a signed-in user where the data is kept
  - the general settings add the sign-out of every device
- demo-login.spec.ts: the demo button signs in to the shared account and shows its sample
- github-login.spec.ts: github login works without an email
- sid-login.spec.ts: sid login of a new sub makes sid:<sub>
- sessions.spec.ts
  - signout everywhere ends the other browser's session
  - signing out of every device from the settings page signs out the other browsers too
  - a failed sign-out of every device keeps the user signed in and says so
  - a browser with the cookie cache keeps its access until the cache window passes, then is signed out
- guest.spec.ts: guest can create, import, export, edit, practice, manage devices and delete without cloud persistence（ログインは要らないが、`/edit` が `/api/auth/get-session` の答えを待ち「ログイン状態を確認中」のまま `li[data-pack-id]` が出ない。トレースの /api への要求は get-session だけ）
- interests.spec.ts: an account keeps its interests after a reload
- packs-migration.spec.ts: account › an account row with copies of official packs loses the copies and their records, not its own pack
- play-layout.spec.ts
  - the list name and the device menu do not overlap in the play header with a device with a long name
  - the list name and the device menu do not overlap in the play header with the built-in device
- theme.spec.ts: OS defaults, manual choice, reload, navigation, focus and tab synchronization（`/api/auth/get-session` の 404 がコンソールに出る）
- welcome.spec.ts: a new account is toured too, and a failed interests save can be retried
- screenshots.spec.ts（`/api/auth/*` がない分、ヘッダーやサインイン画面が違う）
  - / looks the same (light)、/input looks the same (light)、/settings looks the same (light)
  - on a phone the menu opens as a drawer
  - the top of the guide looks the same
  - the sign-in page looks the same / in English / in dark mode / on a phone
  - result-shared looks the same、shared-ended looks the same
  - signed in › the top bar shows the account menu and where the data is saved
  - signed in › the general settings show the account

不安定: `word-editor.spec.ts` の「row menu and Alt+Arrow keys reorder and delete words」は全体を走らせると落ち、単独だと通る（並列の負荷による）。出発点の一覧からは外して考える。

## Kotlin の出発点

typle-r v2.68.2、Kotlin は `/api/health`、`/api/workspace`、`/api/workspace/records` だけ（`/api/auth/*` が未実装）。2026-11-28、364 件のうち 317 件が通り、39 件が落ち、8 件は走らなかった（serial の後続）。落ちた理由は Go の出発点と同じ（ログイン・セッション・デモが要る spec と、`get-session` に画面が依る spec、サインイン状態のスクリーンショット）。ハーネスが原因の落ち方はなかった。Go の一覧にあった「`word-editor.spec.ts` の不安定な1件」は今回は通った。

- account-saves.spec.ts
  - a signed-in user creates and renames a list, practises it and deletes the record, all saved to the account
  - a save refused because another screen saved first says so, keeps the draft, and goes through when sent again
  - an open screen shows itself signed out once the login was ended on another device
- account.spec.ts
  - user menu signs out and returns to home
  - a failed sign-out keeps the user signed in and says so
  - switching account refreshes the workspace without exposing the previous list
  - a failed session check keeps the signed-in user and the cloud lists
  - the first session check is tried again until it answers
  - a session check that hangs gives way to the next one
- aria-snapshots.spec.ts（signed in）
  - the top bar says the data is saved to the account, and the menu names the user
  - home tells a signed-in user where the data is kept
  - the general settings add the sign-out of every device
- demo-login.spec.ts: the demo button signs in to the shared account and shows its sample
- github-login.spec.ts: github login works without an email
- guest.spec.ts: guest can create, import, export, edit, practice, manage devices and delete without cloud persistence
- interests.spec.ts: an account keeps its interests after a reload
- packs-migration.spec.ts: account › an account row with copies of official packs loses the copies and their records, not its own pack
- play-layout.spec.ts
  - the list name and the device menu do not overlap in the play header with the built-in device
  - the list name and the device menu do not overlap in the play header with a device with a long name
- screenshots.spec.ts
  - the sign-in page looks the same / in English / in dark mode / on a phone
  - the top of the guide looks the same
  - / looks the same (light)、/input looks the same (light)、/settings looks the same (light)
  - on a phone the menu opens as a drawer
  - result-shared looks the same、shared-ended looks the same
  - signed in › the top bar shows the account menu and where the data is saved
  - signed in › the general settings show the account
- sessions.spec.ts
  - signout everywhere ends the other browser's session
  - signing out of every device from the settings page signs out the other browsers too
  - a failed sign-out of every device keeps the user signed in and says so
  - a browser with the cookie cache keeps its access until the cache window passes, then is signed out
- sid-login.spec.ts: sid login of a new sub makes sid:<sub>
- theme.spec.ts: OS defaults, manual choice, reload, navigation, focus and tab synchronization
- welcome.spec.ts: a new account is toured too, and a failed interests save can be retried

走らなかった 8 件は上のどれかの serial の後続。
