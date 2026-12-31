Rails.application.routes.draw do
  # Every answer is JSON; a format in the params also keeps Rails from adding Vary: Accept, X-Requested-With.
  scope "/api", defaults: { format: :json } do
    # GET routes answer HEAD too (Rails runs them and drops the body).
    get "health", to: "health#show"
    match "health", to: "errors#method_not_allowed", via: :all, defaults: { allow: "GET, HEAD" }

    get "workspace", to: "workspaces#show"
    put "workspace", to: "workspaces#update"
    match "workspace", to: "errors#method_not_allowed", via: :all, defaults: { allow: "GET, HEAD, PUT" }

    post "workspace/records", to: "records#create"
    delete "workspace/records", to: "records#destroy"
    match "workspace/records", to: "errors#method_not_allowed", via: :all, defaults: { allow: "POST, DELETE" }

    # Signing out of every device and the demo account's reset. Only the methods their route files export are served;
    # HEAD of a GET-only path is a 405 too (Next.js does not answer it with GET).
    post "account/signout-everywhere", to: "accounts#signout_everywhere"
    match "account/signout-everywhere", to: "errors#method_not_allowed", via: :all, defaults: { allow: "POST" }
    match "demo/reset", to: "errors#method_not_allowed", via: :head, defaults: { allow: "GET" }
    get "demo/reset", to: "demo#reset"
    match "demo/reset", to: "errors#method_not_allowed", via: :all, defaults: { allow: "GET" }

    # The weekly report: its setting, the run Vercel Cron calls, and the List-Unsubscribe URL of the mail (every method goes to
    # the handler, which looks at its setting first).
    match "account/weekly-report", to: "errors#method_not_allowed", via: :head, defaults: { allow: "GET, PUT" }
    get "account/weekly-report", to: "weekly_reports#show"
    put "account/weekly-report", to: "weekly_reports#update"
    match "account/weekly-report", to: "errors#method_not_allowed", via: :all, defaults: { allow: "GET, PUT" }
    match "weekly-report/send", to: "errors#method_not_allowed", via: :head, defaults: { allow: "GET" }
    get "weekly-report/send", to: "weekly_reports#deliver"
    match "weekly-report/send", to: "errors#method_not_allowed", via: :all, defaults: { allow: "GET" }
    match "unsubscribe", to: "weekly_reports#unsubscribe", via: :all

    # Better Auth's paths typle-r's authPaths allows (Auth::BaseController refuses them by any other method, HEAD too).
    get "auth/get-session", to: "auth/sessions#show", format: false
    post "auth/sign-out", to: "auth/sessions#destroy", format: false
    post "auth/sign-in/local", to: "auth/logins#local", format: false
    post "auth/sign-in/demo", to: "auth/logins#demo", format: false
    post "auth/sign-in/social", to: "auth/social#create", format: false
    post "auth/sign-up/email", to: "auth/email#sign_up", format: false
    post "auth/sign-in/email", to: "auth/email#sign_in", format: false
    post "auth/send-verification-email", to: "auth/email#send_verification", format: false
    post "auth/confirm-email", to: "auth/email#confirm", format: false
    post "auth/request-password-reset", to: "auth/email#request_reset", format: false
    post "auth/reset-password", to: "auth/email#reset", format: false
    post "auth/change-password", to: "auth/email#change", format: false
    get "auth/callback/github", to: "auth/callbacks#show", format: false, defaults: { provider: "github" }

    # Better Auth's paths: Auth::BaseController answers each one typle-r's authPaths does not allow with 404 notFound.
    match "auth/*path", to: "auth/base#not_found", via: :all, format: false
    # /api/auth/ itself goes through Auth::BaseController too, so that the rate limit counts it (/api/auth, which Rails
    # routes here as well, is not counted: it is no Better Auth path).
    match "auth", to: "auth/base#not_found", via: :all, format: false
  end

  root to: "errors#not_found", via: :all, defaults: { format: :json }
  match "*path", to: "errors#not_found", via: :all, format: false, defaults: { format: :json }
end
