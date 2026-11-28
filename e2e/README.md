# E2E: typle-r の Playwright を、プロキシの後ろの実装に向けて走らせる

typle-r 自身の E2E (`$TYPLE_R/tests/e2e`) を、`/api/*` だけ実装側に差し替えて走らせる仕組み。

```
ブラウザ -> プロキシ :3101 --/api, /api/*--> 実装 :3110 (backends.cjs)
                          \--それ以外-------> next start :3102
```

- `proxy.cjs`: 上の振り分けをするだけの小さなリバースプロキシ（Host はそのまま、リダイレクトは追わない、`X-Forwarded-For` を足す）。`proxy.test.cjs` が試す。
- `backends.cjs`: 実装ごとの起動コマンドとポート。`go`（3110）と `rails`（3112、手元の Ruby で `bin/rails server` を production で立てる）。Kotlin・Laravel はそれぞれの計画で足す。
- `playwright.config.cjs`: typle-r の `playwright.config.ts` と同じ workers・timeout・expect・retries・env。`@playwright/test` は `$TYPLE_R` のものを使う。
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

## Go の結果

2026-11-28、typle-r v2.68.2（`400c716a`）に対して、Go（`/api/*` の全部の経路）で 364 件すべてが通った（macOS、6 workers、`screenshots.spec.ts` を含む）。下の出発点で落ちていた 40 件と走らなかった 8 件も含む。

- CI（`.github/workflows/ci.yml` の `e2e-go`）は、同じ commit の typle-r を取ってきて Linux で走らせる。`screenshots.spec.ts` は Linux では自分で skip する。
- 同じ DB を Go の DB テストと使い回すときの注意: `demo:shared` のユーザーがすでにあると、E2E のデモのログインはユーザーを作る道（と、そのときの見本の書き込み）を通らない。Go の `TestDemoReset` は、デモのログインが作るのと同じ行（名前「デモアカウント」、`demo:shared@users.invalid`）を入れる。作る道を確かめたいときは、走らせる前に `typle_auth_users`・`typle_workspaces`・`typle_records` の `demo:shared` の行を消す。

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
## Rails の結果

2026-11-29、typle-r v2.68.2（`400c716a`）に対して、Rails（`/api/*` の全部の経路）で 364 件すべてが通った（macOS、`TYPLE_E2E_WORKERS=4`、`screenshots.spec.ts` を含む）。

```sh
DATABASE_URL=postgresql://postgres:postgres@127.0.0.1:55450/typle_rails_e2e e2e/run.sh rails /path/to/typle-r
```

- Rails は手元の Ruby（`rails/.ruby-version`）で、`rails/vendor/bundle` の gem を使って立てる（先に `cd rails && bundle install`）。`RAILS_ENV=production`・`TYPLE_BACKEND_COMPARE=1` を付け、ポートは `TYPLE_E2E_RAILS_PORT`（既定 3112）。
- 既定の 6 workers では、ほかの重い仕事と重なった Mac で 359〜361 件になった。落ちたのは毎回別のテスト（`screenshots`・`welcome`・`theme`）で、どれもページの表示を 15 秒待って切れたもの（`/api` の答えではない）。落ちた spec だけを走らせると全部通った。
