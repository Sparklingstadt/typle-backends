import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

// A TCP forwarder for the E2E's Kotlin container (e2e/kotlin.sh): it listens on the container's 127.0.0.1:<port> and
// passes each connection to <host>:<port> (host.docker.internal, the host). The E2E's fake Sparklingstadt ID listens on
// the host's 127.0.0.1:3197, and AUTH_SID_ISSUER (which the browser and Next.js use too) names that address, so the
// backend in the container reaches it at the same URL. Infrastructure of the E2E only: the app knows nothing of it.
//
// Usage: java Forward <listen port> <target host> <target port>
public final class Forward {
    public static void main(String[] args) throws IOException {
        int listen = Integer.parseInt(args[0]);
        String host = args[1];
        int port = Integer.parseInt(args[2]);
        try (ServerSocket server = new ServerSocket(listen, 50, InetAddress.getLoopbackAddress())) {
            while (true) {
                Socket client = server.accept();
                Thread.ofVirtual().start(() -> {
                    try (client; Socket target = new Socket(host, port)) {
                        Thread back = Thread.ofVirtual().start(() -> pipe(target, client));
                        pipe(client, target);
                        back.join();
                    } catch (IOException | InterruptedException e) {
                        // The connection ends; the next one is served.
                    }
                });
            }
        }
    }

    /** Copies from to to until from ends, then ends to's output (half-close), so that the other side sees the end. */
    private static void pipe(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            in.transferTo(out);
            to.shutdownOutput();
        } catch (IOException e) {
            try {
                from.close();
                to.close();
            } catch (IOException ignored) {
                // Already closed.
            }
        }
    }
}
