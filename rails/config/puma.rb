# One process of five threads, as many as the connections of the pool (database.yml) and of Next.js's pg pool.
threads_count = ENV.fetch("RAILS_MAX_THREADS", 5)
threads threads_count, threads_count
port ENV.fetch("PORT", 3000)
pidfile ENV["PIDFILE"] if ENV["PIDFILE"]
# Puma buffers a whole body (in memory, then in a temporary file, which is memory too on Cloud Run) before the app
# sees the request, on any path and without a login. Past 2 MiB it stops reading: when Content-Length says more, or
# once the chunks of a chunked body add up to more, it answers 413 with the text "Payload Too Large" and closes the
# connection, without calling the app (so without the JSON body and the headers of Typle::BackendGate). The app
# takes 1 MiB (ApplicationController::MAX_BODY_BYTES), so a body between the two is still answered by the app, with
# 413 workspaceTooLarge after its other checks, as before.
http_content_length_limit 2 << 20
