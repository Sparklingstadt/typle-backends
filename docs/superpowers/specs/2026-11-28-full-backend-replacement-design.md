# typle のバックエンドを4つの実装で完全に置き換えられるようにする（設計）

日付: 2026-11-28 ／ 対象: typle-r v2.68.2（`origin/main` の `400c716a`。API は v2.68.1 の `81c6737b` と同じ）

## 目的

Go・Kotlin・Rails・Laravel のどれをバックエンドにしても、Typle が最後まで動くことを確かめる。そして、同じアプリのバックエンドを4つの言語で書いた**学習用の教材**にする。

これまでの typle-backends は、速さを比べるために API の一部（`/api/health`・`/api/workspace`・`/api/workspace/records`）だけを実装していた。ログインは Next.js が発行した Cookie を読むだけだった。この設計で、typle-r の Next.js が受け持つ `/api/*` を全部、各実装だけで答えられるようにする。

ユーザーが決めたこと:

- 目的は「どの実装でも Typle が動くことを確かめ、教材にする」。本番を移すことではない。
- 範囲は完全な置き換え。typle-r の `/api/*` の6つの経路を全部、4つの実装すべてに持たせる。
- 画面と各実装は、typle-backends 側に置くプロキシでつなぐ。`/api/*` は選んだ実装へ、それ以外は Next.js へ送る。typle-r には手を入れない。

## 目標

1. 4つの実装が、次の経路すべてに typle-r と同じ状態コード・同じ JSON の値・同じ Cookie・同じ DB の結果で答える。

   | 経路 | メソッド | 今 |
   |---|---|---|
   | `/api/health` | GET・HEAD | あり |
   | `/api/workspace` | GET・HEAD・PUT | あり |
   | `/api/workspace/records` | POST・DELETE | あり |
   | `/api/auth/get-session` | GET | **新規** |
   | `/api/auth/sign-out` | POST | **新規** |
   | `/api/auth/sign-in/social`（`provider` が `github`・`sid`） | POST | **新規** |
   | `/api/auth/callback/github` | GET | **新規** |
   | `/api/auth/callback/sid` | GET | **新規** |
   | `/api/auth/sign-in/local`（開発用のログインが有効なときだけ） | POST | **新規** |
   | `/api/auth/sign-in/demo`（`DEMO_LOGIN=1` のときだけ） | POST | **新規** |
   | `/api/auth/` のそれ以外 | すべて | **新規**（`404 {"error":"notFound"}`） |
   | `/api/account/signout-everywhere` | POST（ほかは 405） | **新規** |
   | `/api/demo/reset` | GET（ほかは 405） | **新規** |

2. **合格の基準**: typle-r の Playwright の E2E（`tests/e2e`、53 ファイル）が、プロキシの後ろに置いた4つの実装それぞれで全部通る。画面は typle-r の `next start` で、偽の Sparklingstadt ID（`tests/e2e/fakeSid.cjs`）も typle-r のものを使う。
3. 4つの実装それぞれの単体テストで、新しい経路を確かめる。共通にできる入力と答えは、今までどおり `tests/fixtures` の形で持つ。
4. 教材として読めること。各実装の README に、どのファイルがどの経路を受けるか、Better Auth の何に合わせたかを書く。

## 目標にしないこと

- 本番を移すこと。typle-r に振り分けを戻すこと。typle-r のファイルを変えること。
- Better Auth が持つのに typle-r が HTTP で開けていない機能（メールとパスワードでのログイン、セッションの一覧、アカウントの連携、ユーザーの更新や削除など）。typle-r と同じく 404 にする。
- Sparklingstadt ID のアカウントを既存のアカウントにつなぐ手作業（typle-r の `npm run sid:link`）。DB にすでにつながった行があれば、それを読むだけでよい。
- 応答のバイト列を Next.js とそろえること。そろえるのは JSON としての値（今までの基準と同じ）。
- 本物の GitHub・Sparklingstadt ID でのログインを、自動テストで通すこと。GitHub の戻りは、偽の GitHub に向けたテストで確かめる（後述）。

## 失敗とみなすこと

- 1つの実装でも E2E が通らないのに「置き換えられる」と書くこと。
- E2E を通すために、typle-r のテストや画面を書き換えること。
- ログインまわりの守りが typle-r より弱くなること。たとえば次のようなもの。
  - OAuth の `state` や PKCE を確かめない。
  - ID トークンの署名・発行者・宛先・nonce を確かめない。
  - 書き込みで Origin を確かめない。
  - `callbackURL` を AUTH_URL のオリジンの外へ送ってしまう。
- GitHub やアカウントのトークンを DB に残すこと。typle-r は残さない（`NO_TOKENS`）。
- Next.js と各実装で、同じ DB と同じ `BETTER_AUTH_SECRET` を使っているのに、片方で作ったログインがもう片方で読めないこと。

## 今の作り（調べた結果）

### typle-r の `/api/*`

- typle-r のページは DB にもセッションにも直接触れない（`src/app` の `/api` の外に `src/server` を読むものはない）。サーバーの処理は `/api/*` の6つの Route Handler に全部ある。
- `/api/auth/*` は `toNextJsHandler(auth)` だけで、Better Auth 1.7.28 が答えている（`src/server/betterAuth.ts`）。typle-r が足しているものは次のとおり。
  - `authPaths.ts`: 上の表の7つの経路だけを開け、ほかは `404 {"error":"notFound"}`。`sign-in/social` に `idToken` が付いていたら 400。
  - `localLogin.ts`: `github:0`（名前は「ローカル練習用」）でログインする。`readLoginSettings().localLogin` のときだけ。
  - `demoLogin.ts`: `demo:shared` でログインする。セッションは2日。ユーザーを初めて作ったときに `resetDemoWorkspace` を呼ぶ。
  - `sidLogin.ts`: Sparklingstadt ID の ID トークンからユーザーを作る（`sidUser`）。`typle-sid-relogin` Cookie も扱う。サインアウトで置き、Sparklingstadt ID のログインが成功したら消し、あれば `prompt=login` を付ける。
  - `authUser.ts`: アカウント ID（`github:<n>`・`sid:<sub>`・`demo:shared`）、作り物のアドレス（`<id>@users.invalid`）、GitHub のプロフィールからユーザーを作る `githubUser`。
  - `betterAuth.ts` の設定:
    - セッションは30日で、延長しない。
    - Cookie のキャッシュは `COOKIE_CACHE_SECONDS`（1〜300、既定 300）。
    - レート制限は `/sign-in/social` が 60 秒に 100 回、`/sign-in/demo` が 60 秒に 20 回、`/get-session` が 10 秒に 1000 回。
    - アカウントの自動連携はしない。
    - ユーザーの作成と更新でアドレスを固定し、トークンを消す hook がある。
    - エラーのときは `/signin?error=<code>` に戻す。
- `/api/account/signout-everywhere`（`accountApi.ts`）は次の順に答える。
  1. 設定がなければ 503 `authUnavailable`。
  2. POST 以外は 405。
  3. 同じ Origin でなければ 403 `forbiddenRequest`。
  4. キャッシュを使わずにセッションを読む。
  5. デモアカウントなら 403 `demoAccount`。
  6. そのユーザーのセッションを全部消す。失敗したら 503 `databaseUnavailable`。
  7. 204 を返し、セッションの Cookie 2つを消して、`typle-sid-relogin=1` を置く。
- `/api/demo/reset`（`demoReset.ts`）は次のとおり。
  - `Authorization: Bearer <CRON_SECRET>` でなければ 401 `loginRequired`。比べ方は一定時間。
  - `DEMO_LOGIN` が `1` でなければ 404。
  - 終わったデモのセッションを消し、見本（`demoWorkspace.ts`）を保存と同じ形で書く。衝突したら3回まで試す。
  - 答えは `200 {"revision": n}`。

### 画面（Better Auth のクライアント）が頼っていること

- `src/lib/session.tsx` は `createAuthClient({ basePath: '/api/auth' })` を使う。`get-session` を直接 fetch し、200 の答えだけをログイン中として読む。ログインの開始は `sign-in/social` の `{ url, redirect }` を読んで移動する。
- 開発用のログインとデモのログインは、それぞれ POST して `{ user }` を受ける。

### E2E が頼っていること（実装が合わせなければならない細部）

- `tests/e2e/account.ts` は、DB に `typle_auth_users` と `typle_auth_sessions` の行を直接作る。Cookie `better-auth.session_token` の値は `<token>.<HMAC-SHA256 の base64>` を URL エンコードしたもので、これを自分で置く。今の4実装が読んでいる形と同じ。
- `sessions.spec.ts` の最後のテストは次を確かめる。今の4実装は毎回行を読むので、ここが新しく要る。
  - `get-session` が `better-auth.session_data` Cookie（キャッシュ）を置く。
  - セッションの行を消しても、キャッシュの窓（E2E では 3 秒）のあいだは `/api/workspace` が 200 で答える。
  - `signout-everywhere` はキャッシュを使わない。
  - 窓が過ぎたら 401 になる。
- `github-login.spec.ts` は、`sign-in/social` が 200 で `url` を返すことを確かめる。中身は `https://github.com/login/oauth/authorize`、`redirect_uri` が `<origin>/api/auth/callback/github`、scope なし、`client_id`、`state` 付き。
- `sid-login.spec.ts` は、偽の Sparklingstadt ID（`fakeSid.cjs`）を相手に、ログインの開始から戻りまでを通す。
- `removed.spec.ts` は、開けていない `/api/auth` の経路が 404 `{"error":"notFound"}` になることを確かめる。本番のビルドでは `sign-in/local` も 404。
- `security-headers.spec.ts` は、`/api/*` の答えにも next.config.mjs と同じセキュリティのヘッダーが付くことを確かめる。`/api/auth/session` も対象。プロキシを通ると Next.js の設定は効かないので、各実装が自分で付ける。

### 表

typle-r の `db/migrations` が持つ（写しは `db/migrations`）。`typle_auth_users`・`typle_auth_sessions`・`typle_auth_accounts`・`typle_auth_verifications` が Better Auth の表。`typle_auth_limits` もあるが、今の Better Auth の設定は読んでいない。

## 方法（検討した案）

画面と各実装のつなぎ方:

- **A. typle-backends 側のプロキシ（選んだ）**: 受け口を1つ置き、`/api/*` は選んだ実装へ、それ以外は Next.js へ送る。typle-r には手を入れず、確かめる仕組みが typle-backends の中で完結する。
- B. typle-r に、`/api/*` を環境変数で別のサーバーへ送る振り分けを戻す。Vercel 上の本物の Typle を各実装で動かせる。その代わり、本番のリポジトリに比較用の仕組みがまた入る。v2.60.5 で外した理由に戻ってしまう。

範囲（最初は速さの比較が目的だったので、範囲も絞っていた）:

- **完全な置き換え（選んだ）**: ログインの戻り（`callback/*`）まで作る。目的が「動くことを確かめる」に変わったので、戻りがなければ Typle にログインできない。
- 速さを測れるものだけ（戻りを作らない）: 速さの比較が目的だったときの案。今の目的には足りない。

Better Auth との合わせ方（**設計者の判断**）:

- Cookie の名前・署名・`session_data` の形・`typle_auth_verifications` に置く OAuth の状態は、Better Auth 1.7.28 と同じ形で読み書きする。そうすれば、同じ DB と同じ secret の Next.js と行き来しても、ログインが切れない。これを「失敗とみなすこと」にも入れた。教材としても「同じ約束を4つの言語で守る」という筋が通る。
- 細部は Better Auth 1.7.28 のソース（typle-r の `node_modules/better-auth`、`better-call`）を正とする。この設計書には書き写さない。

## 決まっていること

### 置き場所と構成

- 各実装の新しい経路は、それぞれの今の構成に足す。
  - Go: `server/internal/` に auth のパッケージを足す。
  - Kotlin: `kotlin/src/main/kotlin/typle/server` に足す。
  - Rails: コントローラーと `app/lib/typle`。
  - Laravel: コントローラーと `app/Typle`。
- 書き方は今の方針を引き継ぐ。Rails は Rails らしく、Laravel は Laravel らしく書く。Go と Kotlin は typle-r の TypeScript に沿った移植にする。
- 外部の OAuth・OIDC・JWT のライブラリーを使うかどうかは、各実装に任せる（後述）。

### 設定

typle-r と同じ名前の環境変数を読む。

- 今まで: `AUTH_URL`・`BETTER_AUTH_SECRET`・`DATABASE_URL`（または `POSTGRES_URL`）・`DEMO_LOGIN`
- 新しく: `AUTH_GITHUB_ID`・`AUTH_GITHUB_SECRET`・`AUTH_SID_ISSUER`・`AUTH_SID_ID`・`AUTH_SID_SECRET`・`CRON_SECRET`・`COOKIE_CACHE_SECONDS`
- 開発用のログインを開ける条件は typle-r の `src/server/settings.ts`（`readLoginSettings`）と同じにする。本番の設定（E2E の設定）では閉じる。

### プロキシと E2E

- 置き場所は `e2e/`（新しいディレクトリー）。
  - 小さなプロキシ（Node の標準ライブラリーだけで書く）。
  - typle-r のチェックアウトを指して、その `tests/e2e` を走らせる Playwright の設定。
  - 1つの実装を指定して起動するスクリプト。
- プロキシは `http://127.0.0.1:3101` で受ける。typle-r の E2E は `origin` をこの値に決め打ちしているため。
  - `/api/` で始まるものは選んだ実装へ送る。
  - それ以外は `next start`（別のポート）へ送る。
  - ヘッダー（Cookie・Origin・Host）と、`Set-Cookie`・リダイレクトをそのまま通す。
- Next.js・偽の Sparklingstadt ID・各実装には、typle-r の `playwright.config.ts` と同じ環境変数を渡す。
- 実行に要る DB は、今の CI と同じく `scripts/migrate-test-db.sh` で作る。
- 合わせる typle-r の版は、今の写しと同じく README の表に書き、`scripts/sync-from-typle-r.sh` で写し直す。E2E は写さずに、typle-r のチェックアウトから直接読む。

### GitHub の戻りの確かめ方

E2E は、GitHub の戻りを通さない（コードとプロフィールの取得はサーバーの中で起き、ブラウザーから差し替えられないため）。typle-r の `tests/betterAuthProviders.test.cjs` と同じく、各実装の単体テストで、偽の GitHub（トークンと `/user` を返す小さなサーバー）に向けて確かめる。確かめることは次の3つ。

- 戻りで、ユーザー・アカウントの行とセッションができる。
- アドレスを読まずに `github:<id>` になる。
- トークンを残さない。

GitHub のエンドポイントの URL は、テストのときだけ差し替えられるようにする。

### CI

`.github/workflows/ci.yml` に、4つの実装それぞれで E2E を走らせるジョブを足す。typle-r のチェックアウトは、README に書いた版の commit を取ってくる。

### 文書

- README の「実装している API」「同じ動きにそろえる方法」「実装が合わせている typle-r の版」を書き換える。比較用だけではなく、置き換えられることを書く。
- 「4つとも毎回行を読む」と書いた段は、Cookie のキャッシュを読むようになるので直す。
- 各実装の README に、経路とファイルの対応と、Better Auth の何に合わせたかを書く。

## 進め方

1. プロキシと E2E の仕組みを先に作り、今の4実装で「どの E2E が落ちるか」を一覧にする（ログインまわりが落ちるはず）。
2. Go で全部を通す。ここで分かった Better Auth との細かい合わせ方（Cookie のキャッシュの形、OAuth の状態の置き方など）を、`docs/` に短い覚え書きとして残す。
3. 覚え書きを見ながら、Kotlin・Rails・Laravel に広げる。1つ終わるごとに E2E を全部通す。
4. CI と文書。

## 実装する人に任せること

- 各実装で OAuth・OIDC・JWT（ID トークンの署名の検証、JWKS の取得）に外部のライブラリーを使うかどうか。使うなら、その言語でよく使われているものにし、README に理由を書く。
- レート制限。Better Auth と同じ規則を、プロセスの中のメモリで数える（Better Auth の既定と同じく、`typle_auth_limits` は使わない）。どの層で数えるかは各実装に任せる。
  - 注意: プロキシを通ると、各実装に届く接続元はすべて 127.0.0.1 になる。そのため、並列の E2E が `/sign-in/demo` の「60 秒に 20 回」に当たるおそれがある。Better Auth 1.7.28 が IP を何から決めているか（`X-Forwarded-For` を読むのか、IP が取れないときは数えないのか）をソースで確かめる。そのうえで、プロキシが付けるヘッダーと各実装の数え方をそれに合わせる（**設計者の判断**）。
- Sparklingstadt ID のディスカバリー文書と鍵をいつ取りに行くか。起動時か、最初のログインのときか。
- ファイルの分け方、テストの細かさ、覚え書きの形。
