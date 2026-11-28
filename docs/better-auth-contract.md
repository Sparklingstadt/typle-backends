# Better Auth に合わせる細部（`/api/auth/*` などの覚え書き）

typle-r（v2.68.2）の `/api/*` を別の言語で答えるときに、Better Auth（1.7.28）のソースを読まずに済むようにするための覚え書きです。Go（`server/`）で typle-r の E2E を全部通すまでに確かめたことを、経路ごとにまとめました。Kotlin・Rails・Laravel を Go と同じところまで広げる人に向けて書いています。Rails は Go を手本に広げ終えています（下の「Rails で引っかかったところ」）。

- 「ソース」は、typle-r のチェックアウトの `src/...` と、その `node_modules` の `better-auth/dist/...`・`@better-auth/core/dist/...`・`better-call/dist/...` です。
- Go の対応するファイルも添えます。Go のコメントにも、それぞれがどのソースに合わせたかが書いてあります。迷ったら Go のテスト（`server/internal/web/auth_*_test.go`・`server/internal/auth/*_test.go`・`server/internal/session/cache_test.go`）が答えの例になります。
- 「typle-r の設定」は `src/server/betterAuth.ts`（Better Auth の設定と hooks）・`authPaths.ts`（通す経路）・`authUser.ts`（ユーザーの ID とアドレス）・`localLogin.ts`・`demoLogin.ts`・`sidLogin.ts` です。

## 全体に共通すること

### 設定（環境変数）

| 変数 | 使い道 |
|---|---|
| `BETTER_AUTH_SECRET` | Cookie の署名、Cookie のキャッシュの署名、state Cookie の署名 |
| `AUTH_URL` | 自分のオリジン（Origin の確かめ・既定の callbackURL・エラーページ `${origin}/signin`）。`https:` なら Cookie の名前に `__Secure-` が付き、`Secure` が付く |
| `DATABASE_URL`（なければ `POSTGRES_URL`） | DB |
| `COOKIE_CACHE_SECONDS` | Cookie のキャッシュの長さ。既定 300。1〜300 の整数だけを受け、それ以外は 300（`cookieCacheSeconds`） |
| `AUTH_GITHUB_ID`・`AUTH_GITHUB_SECRET` | GitHub のログイン。両方あるときだけ |
| `AUTH_SID_ISSUER`・`AUTH_SID_ID`・`AUTH_SID_SECRET` | Sparklingstadt ID（OpenID Connect）のログイン。3つともあるときだけ |
| `DEMO_LOGIN=1` | デモのログイン（`/sign-in/demo`）と `/api/demo/reset`。なければデモアカウントのセッションも断る |
| `LOCAL_DEVELOPMENT_LOGIN=1` | 手元の開発用ログイン（`/sign-in/local`）。`VERCEL=1` でなく、`AUTH_URL` が `http:` で、ホストが loopback（か `LOCAL_DEVELOPMENT_LAN_HOST` の私的アドレス）のときだけ |
| `CRON_SECRET` | `/api/demo/reset` の `Authorization: Bearer` |
| `NODE_ENV` | `production` のときだけレート制限が効く。`development`・`test` ではクライアントのアドレスを `127.0.0.1` とみなす |

`BETTER_AUTH_SECRET` か `AUTH_URL` がないと、typle-r では `betterAuth.ts` の読み込みが throw します。Go は `/api/auth/*` を本文なしの 500 で答えます（`web/auth_getsession.go` の `authReady`）。

### 通す経路（`src/server/authPaths.ts`）

`/api/auth/*` のうち、次だけに答えます。ほかは `404 {"error":"notFound"}`（typle-r の `refuse` の形）。

| メソッド | 経路 | 条件 |
|---|---|---|
| GET | `/api/auth/get-session` | |
| POST | `/api/auth/sign-out` | |
| POST | `/api/auth/sign-in/social` | |
| GET | `/api/auth/callback/github`・`/api/auth/callback/sid` | |
| POST | `/api/auth/sign-in/local` | 手元の開発用ログインが有効なとき |
| POST | `/api/auth/sign-in/demo` | `DEMO_LOGIN=1` のとき |

- 順番に注意: **レート制限が先**で、404 はそのあとです（Better Auth の `onRequest` が plugin の hook より先に走る）。404 になる経路の要求も数に入ります。
- Go: `server/internal/auth/paths.go`（`PathAllowed`）、`server/internal/web/web.go`（`New`）。

### 答えの書き方

- Better Auth の答えの JSON は `JSON.stringify` のバイト列で、**末尾に改行がありません**（better-call）。`Content-Type: application/json`。typle-r 自身の経路（`/api/workspace` など、`src/server/response.ts` の `reply`）は末尾に改行があり、`Cache-Control: private, no-store`・`Vary: Cookie` が付きます。混ぜないこと。
- `JSON.stringify` は `<`・`>`・`&`・U+2028・U+2029 をエスケープしません。Go の `encoding/json` はするので、`SetEscapeHTML(false)` か自前の書き出しが要ります（U+2028/9 は `SetEscapeHTML(false)` でもエスケープされるので、Cookie のキャッシュでは自前で書いています。`session/cache.go` の `jsWriter`）。
- APIError の本文は `{"message":…,"code":…}` の順です（`APIError.from`）。code のないものは `{"message":…}` だけ。
- **APIError を投げたときは、それまでに set した Cookie が残ります**（better-call が ctx のヘッダーを APIError に移す）。**APIError でない例外（DB の失敗など）は、本文なし・Cookie なしの 500** です（`better-call/dist/router.mjs` が `new Response(null, {status: 500})` を返す）。
- `next.config.mjs` のセキュリティヘッダー（`X-Frame-Options: DENY` など5つ）は、すべての `/api` の答えに付けます（Go: `web.go` の `securityHeaders`）。

### Cookie

名前は `AUTH_URL` が `https:` なら `__Secure-` を前に付けます。属性はどれも `Path=/; HttpOnly; SameSite=Lax`（https なら `Secure`）。`Set-Cookie` の属性の順は better-call の `serializeCookieValue` のとおり `Max-Age`・`Path`・`HttpOnly`・`Secure`・`SameSite` です（`better-auth/dist/cookies/index.mjs` の `getCookies`、Go: `server/internal/session/cookies.go`）。

| 名前 | 値 | Max-Age |
|---|---|---|
| `better-auth.session_token` | `<token>.<署名>` を `encodeURIComponent` したもの | 2592000（30日、typle-r の `session.expiresIn`） |
| `better-auth.session_data` | Cookie のキャッシュ（下の「compact のキャッシュ」） | `COOKIE_CACHE_SECONDS` |
| `better-auth.dont_remember` | `true` を署名したもの | なし（ブラウザーを閉じるまで） |
| `better-auth.state` | OAuth の state を署名したもの | 300 |
| `typle-sid-relogin` | `1`（署名なし、`__Secure-` も付かない） | 2592000 |

- 署名（`signCookieValue`）: `token + "." + base64(HMAC-SHA256(secret, token))`。base64 は**標準のアルファベットでパディング付き**（44文字）。読むときは値を URL デコードし（できなければそのまま）、最後の `.` で分け、署名が 44 文字で一致するときだけ受けます（`getSignedCookie`、Go: `session/session.go` の `Token`・`Sign`）。
- 消すとき（`expireCookie`）は `名前=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax`。同じ答えの中で先に set した同名の Cookie は取り除いてから足します。
- `session_data` が 4 KB を超えると `.0`・`.1` に分かれますが、typle-r の行はずっと小さいので Go は分けず、分かれたものは読みません（行を読みにいく）。

### 本文の読み方（POST の `/api/auth/*`、better-call の `getBody` と router）

| 本文 | 答え |
|---|---|
| `Content-Type` が `application/json` 以外（`application/x-www-form-urlencoded` も） | `415 {"message":"Content-Type \"<ヘッダーの値そのまま>\" is not allowed. Allowed types: application/json"}` |
| `Content-Type` がなく、本文が空でない | 415（`Content-Type is required...`） |
| `Content-Type` がなく、本文が空 | 本文なし（`undefined`）として続ける。Next.js は POST にいつも本文のストリームを付けるので、空でも「本文なし」にはならない |
| `application/json` で壊れた JSON（空の本文も） | `400 {"message":"Invalid JSON in request body","code":"BAD_REQUEST"}` |

UTF-8 の BOM は先に落とします（`request.json()` と同じ）。

本文のあとの順番（router）: `originCheckMiddleware` → plugin の before hook → 本文の zod スキーマ（`400 VALIDATION_ERROR`、メッセージは zod の issue を `"; "` でつないだもの）→ `use` の middleware（`formCsrf`）→ 経路の処理。Go: `server/internal/web/auth_body.go`。

### Origin の確かめ（`better-auth/dist/api/middlewares/origin-check.mjs`）

`validateOrigin`（sign-out・sign-in/*）:

- **`Cookie` ヘッダーがあるときだけ**確かめます。
- `Origin`、なければ `Referer` を使います。`Origin: null` で `Sec-Fetch-Site: same-origin` なら、要求自身のオリジンとみなします。
- 空か `null` → `403 {"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}`。
- `AUTH_URL` のオリジン（`new URL().origin` で正規化）と違う → `403 {"message":"Invalid origin","code":"INVALID_ORIGIN"}`。

`originCheckMiddleware` は、そのあとで本文の `callbackURL`（本文になければクエリの `callbackURL`）・`redirectTo`・`errorCallbackURL`・`newUserCallbackURL` を、値があるときに確かめます。

- 文字列でない → `400 {"message":"Invalid <名前>: expected a string"}`。
- 信頼できない → 403 で、code は `INVALID_CALLBACK_URL`・`INVALID_REDIRECT_URL`・`INVALID_ERROR_CALLBACK_URL`・`INVALID_NEW_USER_CALLBACK_URL`。
- 信頼できるのは、`AUTH_URL` のオリジンの絶対 URL と、安全な相対パス（`isSafeRelativeURL`: `/` で始まり、`//`・`/\`・エンコードした `/` で別のホストに逃げないもの）だけです。`javascript:` などは断ります（`trusted-origins.mjs` の `matchesOriginPattern`）。

`formCsrf`（`validateFormCsrf`、sign-in/local と sign-in/demo、セッションのないログイン）:

- `Cookie` があれば `validateOrigin` と同じ。
- `Sec-Fetch-Site`・`-Mode`・`-Dest` のどれかがあれば、サイトをまたぐナビゲーションは `403 {"message":"Cross-site navigation login blocked. This request appears to be a CSRF attack.","code":"CROSS_SITE_NAVIGATION_LOGIN_BLOCKED"}`、それ以外は Cookie がなくても Origin を確かめる。
- `Origin` か `Referer` だけがあれば Origin を確かめる。何もなければ（ブラウザーでないスクリプト）通す。

Go: `web/auth_signout.go`（`checkOrigin`）、`web/auth_login.go`（`formCsrf`）、`web/auth_body.go`（`checkRedirects`・`trustedRedirect`）。

`BETTER_AUTH_TRUSTED_ORIGINS` は typle-r が設定しないので、Go は読みません。

### レート制限（`better-auth/dist/api/rate-limiter/index.mjs`）

- `NODE_ENV=production` のときだけ効きます（`rateLimit.enabled` の既定）。E2E では Go に `NODE_ENV=production` を渡しています（`next start` と同じ）。
- 記憶はプロセスの中（memory storage）。数えるキーは「クライアントのアドレス + `/api/auth` より下のパス」。
- 超えたら `429 {"message":"Too many requests. Please try again later."}` と `X-Retry-After: <秒>`。
- 窓の数え方（`decideConsume`）: 窓が終わっていれば 1 から数え直す。通した要求は窓の始まりを今に動かし、断った要求は動かさない。

規則（上から順に、最初に当たったもの。typle-r の `customRules` が勝つ）:

| パス | 窓 | 回数 | 出どころ |
|---|---|---|---|
| `/sign-in/social` | 60秒 | 100 | typle-r の customRules |
| `/sign-in/demo` | 60秒 | 20 | typle-r の customRules |
| `/get-session` | 10秒 | 1000 | typle-r の customRules |
| `/sign-in*`・`/sign-up*`・`/change-password*`・`/change-email*` | 10秒 | 3 | Better Auth の special rules |
| `/request-password-reset`・`/send-verification-email`・`/forget-password*`・`/email-otp/...` | 60秒 | 3 | Better Auth の special rules |
| ほか | 10秒 | 100 | 既定 |

クライアントのアドレス（`@better-auth/core/dist/utils/ip.mjs` の `getIP`、trustedProxies なし）:

- `X-Forwarded-For` が**有効なアドレスちょうど1つ**のときだけ、それを使います。左は偽れるので、複数並んだ鎖は信用しません。そのときは、そのパスで共有のバケツ `no-trusted-ip` に入ります。「最初の値」ではありません。
- IPv4 を写した IPv6 は IPv4 に、ほかの IPv6 は /64 に丸めます（`normalizeIP`）。
- E2E のプロキシ（`e2e/proxy.cjs`）は、入ってきた `X-Forwarded-For` に相手のアドレスを足します。ブラウザーからは1つになります。
- セッションの行の `ip_address` も同じ `getIP` の値です（読めなければ空。development・test では `127.0.0.1`）。

Go: `server/internal/auth/ratelimit.go`、`web/auth_login.go` の `rateLimit`・`sessionAddress`。

## compact のキャッシュ（`better-auth.session_data`）

typle-r は DB があるので、`cookieCache.strategy` の既定は **compact** です（DB がないと Better Auth の既定は JWE になるので、fixture を作るときは `strategy: 'compact'` を明示すること）。`better-auth/dist/cookies/index.mjs` の `setCookieCache`・`decodeCookieCache`、Go: `server/internal/session/cache.go`。

```
値        = base64url(JSON.stringify({ session: <payload>, expiresAt: <ms>, signature }))   パディングなし
<payload> = { session: <session の行>, user: <user の行>, updatedAt: <ms>, version: "1" }
signature = base64url(HMAC-SHA256(secret, JSON.stringify({ ...<payload>, expiresAt })))     パディングなし
```

- **署名は生のバイト列で作り、生のバイト列で確かめます。** `JSON.stringify({...payload, expiresAt})` は、payload を `JSON.stringify` したバイト列の閉じ括弧 `}` を `,"expiresAt":<ms>}` に置き換えたものと同じです。値を読み直して書き直すと、キーの順やエスケープが変わって署名が合わなくなります。
- 行のキーの順は Better Auth の adapter の出力（`transformOutput` がテーブルの項目の順に並べ、`id` を最後に置く）。日付は `toISOString` の形（UTC、ミリ秒まで、`Z`）。`null` はそのまま `null`。
- `expiresAt` は今 + `COOKIE_CACHE_SECONDS`（0 以下なら 60 秒、`maxAge || 60`）。`updatedAt` は書いた時刻、`version` は `"1"`。
- base64url の読み方（`@better-auth/utils` の `base64Url.decode`）: 最初の `=` で止め、`-` か `_` を含めば URL のアルファベット、含まなければ標準のアルファベットで読む。
- 受けるのは、署名が合い、形が合い（`parseCookieCachePayload` と zod の session・user のスキーマ。日付は `iso8601Regex` に合う文字列）、`version` が `"1"`、キャッシュの `expiresAt` もセッションの `expiresAt` も今より前でないとき（ちょうど今は通る）。JSON のキーは大文字小文字を区別して読み、重なったキーは後のものが勝つ（`JSON.parse`）。
- そのキャッシュが `session_token` の token のものかどうかは、呼ぶ側で確かめます（`session.token` が同じこと）。違えば使いません。
- 試し: `scripts/make-cache-fixture.cjs <typle-r>` が Better Auth 自身の `setCookieCache` で `server/internal/session/testdata/compact-cache.json` を作ります。Go の `EncodeCache` の出力はこれとバイト単位で同じです。

キャッシュを読むのは `get-session` と、typle-r の `/api/workspace`・`/api/workspace/records`（`src/server/account.ts`。`auth.api.getSession` を通るので）です。`/api/account/signout-everywhere` は行を読みます（`disableCookieCache`）。そのため、すべての端末からログアウトしたあとも、ほかの端末はキャッシュが切れるまで（最大 `COOKIE_CACHE_SECONDS`）ログインしたままに見えます。E2E の `sessions.spec.ts` がこれを確かめます。

## 経路ごと

### GET `/api/auth/get-session`

ソース: `better-auth/dist/api/routes/session.mjs`。typle-r の設定は cookieCache（compact）あり、`disableSessionRefresh: true`（セッションを延ばさない）。Go: `web/auth_getsession.go`。

- いつも `Cache-Control: no-store`・`Pragma: no-cache`。
- `session_token` がない・署名が合わない → `200 null`。
- `session_data` が使える（上の条件を満たし、同じ token）→ その行で `200 {"session":{…},"user":{…}}`。**DB を読まない。** クエリ `disableCookieCache` があれば使わない。
- `session_data` があるが使えない → それを消す Cookie を set して、行を読む。
- 行がない、または `expires_at` が今より前 → `session_token`・`session_data`・`dont_remember` を消す Cookie（要求に `session_data` があれば、それをもう一度消す。`sessionStore.clean()` の分）。期限切れの行は消す。`200 null`。
- 行がある → `200 {"session":{…},"user":{…}}`（行の項目を全部、キャッシュと同じ順で）と、新しい `session_data`。ただし `dont_remember` Cookie があるか、クエリ `disableRefresh` があれば `session_data` は set しない。
- クエリの真偽は `z.coerce.boolean()` なので、空でない文字列は全部真（`"false"` も真）。名前が重なれば最後のもの。
- DB の失敗 → `500 {"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}`（それまでの Cookie は残す）。
- デモアカウントもここでは普通に答えます。断るのはアカウントのデータの経路だけです。

### POST `/api/auth/sign-out`

ソース: `better-auth/dist/api/routes/sign-out.mjs`、typle-r の `sidLogin.ts`（`sidRelogin` の after hook）。Go: `web/auth_signout.go`。

- 本文の読み方 → `validateOrigin`（Cookie があるとき）→ 本文のスキーマ（任意のオブジェクト。`callbackURL` は上の確かめ）。
- `session_token` の行を消す（DB の失敗は記録するだけで、答えは変えない）。
- `session_token`・`session_data`・`dont_remember` を消す Cookie と、`typle-sid-relogin=1; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax`（次の Sparklingstadt ID のログインでパスワードを聞かせる）。
- `200 {"success":true}`。

### POST `/api/auth/sign-in/local`・`/api/auth/sign-in/demo`

ソース: typle-r の `localLogin.ts`・`demoLogin.ts`（Better Auth の `createAuthEndpoint` で作った endpoint）、`better-auth/dist/cookies/index.mjs` の `setSessionCookie`。Go: `web/auth_local.go`・`auth_demo.go`・`auth_login.go`（`signIn`）。

- 本文の読み方 → `originCheckMiddleware` → `formCsrf`。
- ユーザー: local は `github:0`（名前「ローカル練習用」）、demo は `demo:shared`（名前「デモアカウント」）。なければ `typle_auth_users` に作る: `email` は `<id>@users.invalid`（`authUser.ts` の `accountEmail`）、`email_verified` は true、`image` は空文字。
- demo でユーザーを**作ったときだけ**、デモの見本を書き込む（`demoReset.ts`。Go は `web.ResetDemo`）。同時に作られて競合したら、作ったほうだけが書く。
- `typle_auth_sessions` に行を作る: `id`・`token` はどちらも `generateId`（`a-zA-Z0-9` の32文字）、期限は local 30日・demo 2日、`ip_address` と `user_agent`。
- Cookie（`setSessionCookie`）: `session_token`（Max-Age 2592000）、`session_data`。要求に署名の合う `dont_remember` があれば、`session_token` は Max-Age なし、`dont_remember` をもう一度 set、`session_data` も Max-Age なし（中の期限は60秒）。
- `200 {"user":{"id":…,"name":…,"image":…}}`。
- DB や見本の書き込みの失敗 → 本文なしの 500。

### POST `/api/auth/sign-in/social`（ログインを始める）

ソース: `better-auth/dist/api/routes/sign-in.mjs`（`signInSocial`）、`oauth2/state.mjs`・`state.mjs`（`generateState`・`generateGenericState`）、`@better-auth/core` の `social-providers/github.mjs`・`oauth2/create-authorization-url.mjs`、`plugins/generic-oauth/index.mjs`（Sparklingstadt ID）、typle-r の `authPaths.ts`・`sidLogin.ts`。Go: `web/auth_social.go`、`auth/state.go`・`social.go`・`oidc.go`。

順番:

1. 本文の読み方、`originCheckMiddleware`。
2. typle-r の before hook: 本文に `idToken` のキーがあれば `400 {"message":"A login starts at the provider"}`（スキーマより先）。
3. sidRelogin の before hook: provider が `sid` で、`Cookie` ヘッダーに `typle-sid-relogin=` があれば、`additionalParams` に `prompt: "login"` を足す（`{...additionalParams, prompt: "login"}`）。
4. 本文のスキーマ（`socialSignInBodySchema`）→ `400 VALIDATION_ERROR`。
5. provider がない（設定がない、Sparklingstadt ID の discovery が読めない）→ `404 {"message":"Provider not found","code":"PROVIDER_NOT_FOUND"}`。
6. state を作る（下）。
7. `200 {"url":"<認可 URL>","redirect":true}` と `Location`（`disableRedirect` なら `redirect:false` で Location なし）。

state:

- `state` は 32文字のランダム文字列。PKCE の `codeVerifier`（128文字のランダム）、Sparklingstadt ID なら `idTokenNonce`（32文字）、`expiresAt` は今 + 600000 ms。
- `callbackURL` は `body.callbackURL || baseURL`。Go は `AUTH_URL` のオリジンを使う（typle-r のクライアントはいつも `callbackURL` を送るので違いは出ない）。
- 署名した `better-auth.state` Cookie（Max-Age 300）を**先に** set してから、`typle_auth_verifications` に行を作る: `identifier` は `auth-state:<state>`、`value` は `JSON.stringify({...additionalData, callbackURL, codeVerifier, errorURL, newUserURL, expiresAt, requestSignUp, idTokenNonce, oauthState})`（この順）、`id` は `generateId`。
- **行が書けないときは、本文なし・Cookie なしの 500** です。`state.mjs` が `generateGenericState` を `await` せずに `return` するので、`try/catch` が拒否を捕まえず、APIError の「Unable to create verification」は作られません。

認可 URL（`createAuthorizationURL`。パラメーターの順と `URLSearchParams.set` の上書きのしかたまで合わせる）:

- GitHub: `disableDefaultScope` なので、scope は本文の `scopes` だけ。
- Sparklingstadt ID（generic-oauth、OIDC）: `openid` を先頭に足し、PKCE（S256）、`nonce`（`idTokenNonce`）、`additionalParams`。予約された名前（`state` など）は `additionalParams` で上書きできない（スキーマが断る）。
- discovery（`<issuer>/.well-known/openid-configuration`）: 読めない・2xx でない・JSON でない・issuer が URL でない・認可か token のエンドポイントがない・`jwks_uri` がない場合、その provider はないものとして扱う（404）。**失敗は覚えず、次の要求でまた読む**（`retryDiscovery`）。成功はプロセスの間覚える。`jwks_uri` は discovery の URL を基準に解決する。

### GET `/api/auth/callback/github`・`/api/auth/callback/sid`（ログインの戻り）

ソース: `better-auth/dist/api/routes/callback.mjs`、`oauth2/state.mjs`・`state.mjs`（`parseState`・`parseGenericState`）、`oauth2/callback.mjs`、`oauth2/link-account.mjs`（`handleOAuthUserInfo`）、`oauth2/errors.mjs`、`@better-auth/core` の `oauth2/validate-authorization-code.mjs`・`verify-id-token.mjs`、jose 6.2.18 の `jwks/local.js`・`jwks/remote.js`、typle-r の `betterAuth.ts`（hooks・`NO_TOKENS`）・`authUser.ts`・`sidLogin.ts`。Go: `web/auth_callback.go`、`auth/callback.go`・`github.go`・`sid.go`・`oidc.go`・`users.go`。

答えは 500 のほかはすべて **302**（本文は空、`Content-Type: application/json`）。失敗は `<errorURL>?error=<code>`（`error_description` があれば足す）へ。errorURL は state の `errorURL`、なければ `${AUTH_URL のオリジン}/signin`（typle-r の `onAPIError.errorURL`）。失敗のときも、それまでに set した Cookie は残ります。

順番:

1. クエリのスキーマ。同じ名前が2回 → `invalid_callback_request`。
2. `state` がない → `state_not_found`。
3. parseState（この順を守ること）:
   1. `auth-state:<state>` の verification の行を探す。ない → `state_mismatch`。
   2. 行の JSON を読む。読めない → `internal_server_error`。
   3. 行の `oauthState` と、署名した `better-auth.state` Cookie を確かめる。違う・ない → state の errorURL へ `state_mismatch`。**このときは行を消さない**（偽の要求で本物のブラウザーの state を燃やさないため）。
   4. state Cookie を消す Cookie を set し、行を消す。
   5. state の `expiresAt` が過ぎていれば `state_mismatch`。
4. provider の `error`（と `error_description`）はそのまま渡す。`code` がない → `no_code`。provider がない → `oauth_provider_not_found`。
5. code を token に換える:
   - GitHub: `client_secret_post`、リダイレクトは追わない。token の失敗 → `invalid_code`。`/user` が 2xx でない・`id` がない → `unable_to_get_user_info`。`/user/emails` は読まない（アドレスは作るので要らない）。
   - Sparklingstadt ID: まずリダイレクトの `iss` を discovery の issuer と比べる（RFC 9207、違えば `issuer_mismatch`）。state に nonce がなければ `nonce_binding_missing`。token は `client_secret_basic`（本文に client_id を入れない）。失敗 → `invalid_code`。
   - ID トークン（`verify-id-token.mjs`・jose）: `jwks_uri` の鍵で署名を確かめる。`kid` がなければ鍵が1つのときだけ。候補の鍵が2つ以上なら失敗。`alg` は discovery の `id_token_signing_alg_values_supported` のもの（`none`・HS は断る）。`crit` は断る。`iss`・`aud`（配列も）・`exp`・`nbf`（30秒の余裕）・`nonce`・`sub`・`iat` を確かめる。鍵の集まりは10分覚え、知らない `kid` が来たら読み直す（30秒の間隔をあける）。失敗 → `unable_to_get_user_info`。
6. ユーザー（`handleOAuthUserInfo`、accountLinking なし、`overrideUserInfoOnSignIn`、typle-r の databaseHooks）:
   - ID: GitHub は `github:<id>`（名前は `name`、空なら `login`。画像は `avatar_url`）、Sparklingstadt ID は `sid:<sub>`（`email_verified` が true で、sub が決まった形のときだけ）。アドレスは `<id>@users.invalid`。
   - `typle_auth_accounts` に `(provider_id, account_id)` の行がある → その行を更新する（token の列は全部 NULL。typle-r の hook が token を残さない）。ユーザーの名前と画像を写す（空の名前は写さない、アドレスは変えない）。ユーザーを読み直す。
   - 行はないが、同じアドレスのユーザーがいる → `account_not_linked`。
   - どちらもない → ユーザーとアカウントを1つのトランザクションで作る。ユーザーの id は `accountIdFromEmail`（取れなければ `unable_to_create_user`）。アカウントの `scope` は `scopes.join(",")`（なければ NULL でなく空文字）。
   - ユーザーのないアカウントの行 → `unable_to_link_account`。アカウントやユーザーを読むクエリの失敗 → `/signin` へ `internal_server_error`。
7. 30日のセッションの行を作り、sign-in/local と同じ Cookie を set する。Sparklingstadt ID で、要求に relogin の Cookie があれば `typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax` を足す。
8. 新しいユーザーなら `newUserURL`（なければ callbackURL）、そうでなければ `callbackURL` へ 302。

### POST `/api/account/signout-everywhere`

Better Auth の経路ではなく typle-r 自身の経路です。ソース: `src/app/api/account/signout-everywhere/route.ts`、`src/server/accountApi.ts`（`answerSignOutEverywhere`）、`sidLogin.ts`（`withSidRelogin`）。Go: `web/signout_everywhere.go`。

1. ログインの設定がない → `503 {"error":"authUnavailable"}`。
2. POST 以外 → 405（Next.js が先に答える）。
3. 自分のオリジンでない（typle-r の `sameOrigin`。Better Auth の `validateOrigin` ではない）→ `403 forbiddenRequest`。
4. セッションを**行から**読む（キャッシュは使わない）。読めなければ `/api/workspace` と同じ断り（`401 loginRequired` など。`src/server/account.ts`）。
5. デモアカウント → `403 demoAccount`。
6. そのユーザーのセッションの行を全部消す。失敗 → `503 databaseUnavailable`（Cookie は消さないので、もう一度試せる）。
7. `204`、`Cache-Control: private, no-store`、`Vary: Cookie`、`Set-Cookie` を3つ: `session_token` と `session_data` を typle-r の `expired` の形（`名前=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax`。Better Auth の `expireCookie` と属性の順が違う）、`typle-sid-relogin=1; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000`（これも `withSidRelogin` の順で、sign-out のものと順が違う）。

### GET `/api/demo/reset`

typle-r 自身の経路（Vercel Cron が呼ぶ）。ソース: `src/app/api/demo/reset/route.ts`、`src/server/demoReset.ts`・`demoWorkspace.ts`。Go: `web/demo_reset.go`、`server/internal/workspace/demo.go`。

- `Authorization: Bearer <CRON_SECRET>` が合わない（`CRON_SECRET` が空なら何とも合わない。比べるのは定数時間）→ `401 loginRequired`。
- `DEMO_LOGIN=1` でない → `404 notFound`。
- `demo:shared` の期限切れのセッションを消し、ワークスペースを見本に書き換える（`revision` を1つ上げる。競合したら3回まで試す）。
- `200 {"revision":<n>}`。DB の失敗 → `503 databaseUnavailable`。
- 見本は `demoWorkspace(now)` と同じものです。`scripts/make-demo-fixture.cjs` が typle-r から作る `server/internal/workspace/testdata/demo-workspace.json` で確かめます。

## Go で引っかかったところ

- **キャッシュの strategy**: Better Auth を DB なしで起こすと、Cookie のキャッシュの既定は JWE になります。typle-r は DB があるので compact です。fixture を作るときに取り違えやすいところです。
- **署名は書いたバイト列そのもの**: キャッシュを Go の構造体に読んで書き直すと、キーの順・エスケープ・日付の形がずれて署名が合いません。署名は受け取ったバイト列で確かめ、書くときは `JSON.stringify` と同じバイト列を作ります。
- **`encoding/json` のエスケープ**: `<>&` と U+2028/9 をエスケープするので、`JSON.stringify` と違うバイト列になります。名前に `<a&b>` や U+2028 を入れたユーザーで試すこと。
- **`X-Forwarded-For` の「最初の値」**: Better Auth はそれを使いません。アドレスがちょうど1つのときだけ信じ、鎖は共有のバケツに入れます。
- **レート制限は 404 より先**: 通さない経路への要求も数に入ります。`NODE_ENV` が production でないと効きません。
- **APIError と、そうでない例外の違い**: APIError なら Cookie が残り、JSON の本文があります。DB の失敗などは本文も Cookie もない 500 です。sign-in/social の verification の書き込みの失敗は、`await` がないために後者になります。
- **state の行を消す時機**: Cookie を確かめてから消します。先に消すと、state だけを知る第三者の要求で本物のログインが失敗します。
- **空の POST の本文**: Next.js では空でも本文のストリームがあるので、`Content-Type` なしの空の本文は「本文なし」として通り、`application/json` の空の本文は 400 です。
- **エラーの本文のキーの順**: `message` が先、`code` が後です。
- **sign-out と期限切れで消す Cookie**: `session_token`・`session_data` だけでなく `dont_remember` も消します。要求に `session_data` があれば、それをもう一度消す `Set-Cookie` が付きます。
- **似た Cookie の書き方が2つある**: Better Auth の `expireCookie`・`setCookie`（`Max-Age` が先）と、typle-r 自身の `expired`・`withSidRelogin`（`Path` が先、`Max-Age` が最後）。経路によってどちらかに合わせます。
- **`z.coerce.boolean()`**: クエリの `"false"` は真です。
- **GitHub のアドレス**: 本物のアドレスは使わず、`<id>@users.invalid` を作ります。アカウントの token の列は NULL、scope は `""` です。
- **ID トークンの鍵**: jose は、`kid` で絞っても候補が2つ以上残れば失敗にします。最初の1つを使ってはいけません。
- **discovery の失敗は覚えない**: 一度落ちても、次の要求でまた読みます（その間は 404 PROVIDER_NOT_FOUND）。
- **E2E の DB を Go の DB テストと共有するとき**: `demo:shared` のユーザーがすでにあると、E2E のデモのログインはユーザーを作る道を通りません。Go の `TestDemoReset` は、デモのログインが作るのと同じ行を入れます（`e2e/README.md`）。
- **E2E にかかる時間**: 全部が通れば、手元の Mac（6 workers）で1分ほどです。経路が足りないうちは、待ちの timeout（60秒）が重なって25分ほどかかりました。

## Rails で引っかかったところ

Rails（`rails/`）は Go を手本に移しました。そのとき Better Auth のソースと Go が違うと分かったところは、Rails では Better Auth に合わせています（Go は直していません）。

- **Cookie のキャッシュから答える get-session の形**: Better Auth は zod のスキーマが読み直した形で答えます。session は `id`・`createdAt`・`updatedAt`・`userId`・`expiresAt`・`token`・`ipAddress`・`userAgent`、user は `id`・`createdAt`・`updatedAt`・`email`・`emailVerified`・`name`・`image` の順で、`email` は小文字、キャッシュにない `createdAt`・`updatedAt` は今。行から答えるときは adapter の順のままです。Go はキャッシュからも行の順で答えます。
- **`session_data` の分け目の Cookie**: Cookie を消すとき（`sessionStore.clean()`）も書くとき（`sessionStore.chunk`）も、要求にある `session_data` と `session_data.0`・`.1` … を、要求の順に消します。Go は `session_data` だけを扱います。
- **base64url の読み方**: `base64Url.decode` は余りのビットを捨てるので、正しい値の末尾に1文字足したものも通ります。Go は断ります。
- **同時に来た最初のデモのログイン**: ユーザーの挿入で負けたほうは、`createUser` の一意キー違反をエンドポイントが受けないので、本文なしの 500 です。Go は相手の作ったユーザーを読み直して 200 で答えます。Rails では `insert_all`（`ON CONFLICT DO NOTHING`）でなく `insert_all!` で挿入すること。
- **IPv4 を写した IPv6**: `extractIPv4FromMapped` は、7つに分かれて6つ目が `ffff` のアドレスを、前の部分によらず末尾の IPv4 にします（`1:2:3:4:5:ffff:1.2.3.4` は `1.2.3.4`）。Go は /64 に丸めます。
- **state の行の `additionalData`**: `JSON.stringify(JSON.parse(...))` のバイト列で書きます（配列の添え字のキーが先、数は `Number#toString`、空白なし）。Go は本文に書かれたままの JSON を写します。
- **空の `errorCallbackURL`・`newUserCallbackURL`**: `generateState` はそのまま入れるので、行にも `"errorURL":""` と書きます（戻りではないものとして読む）。Go は書きません。

Rails そのものの注意:

- Rails の経路は `request.path` の末尾や重なった `/` を落とすので、`/api/auth/get-session/` が get-session として答えてしまいます。開ける経路とレート制限は、受けたままの経路（`original_fullpath`）で確かめます。
- `Typle::BackendGate` が `CONTENT_TYPE` を `application/octet-stream` に差し替えるので、`/api/auth/*` の本文の `Content-Type` は `env["typle.content_type"]` から読みます。
- `ApplicationController` の `rescue_from`（503）を `/api/auth/*` に効かせないこと。Better Auth の APIError でない失敗は、本文も Cookie もない 500 です。
- rack-test は Cookie がなくても空の `HTTP_COOKIE` を付け、Cookie を覚えるので、「Cookie がなければ Origin を確かめない」を試せません。`/api/auth/*` のテストは `Rack::MockRequest` で送ります（`rails/test/auth_helper.rb`）。
- Ruby 3.4 には WEBrick がないので、偽の GitHub と Sparklingstadt ID は `TCPServer` の小さなサーバーです（`rails/test/fake_http.rb`）。
- ES256 の署名（r‖s の 64 バイト）は、`OpenSSL::ASN1` で DER に直してから `verify` に渡します。
