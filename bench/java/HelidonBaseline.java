import io.helidon.http.Method;
import io.helidon.webclient.api.HttpClientResponse;
import io.helidon.webclient.api.WebClient;
import io.helidon.webserver.WebServer;

import java.net.URI;
import java.time.Duration;

/**
 * The FAIR HTTP comparand for bench/cases/httpio: the same stack Mezze runs — a Helidon WebServer on
 * 127.0.0.1:0 with tcpNoDelay (HttpServerNatives) and one Helidon WebClient reused across requests with a
 * per-request read timeout (IONatives.submitOpen) — driven straight from Java. IoBaseline kernel 7
 * (com.sun.net.httpserver + java.net.http) is a DIFFERENT stack and only a rough bound.
 *
 *   javac -cp bench/cases/httpio/.build/httpio.jar -d bench/java bench/java/HelidonBaseline.java
 *   java  -cp bench/java:bench/cases/httpio/.build/httpio.jar HelidonBaseline <n> <reps>
 */
public final class HelidonBaseline {
    public static void main(String[] args) throws Exception {
        int n = Integer.parseInt(args[0]);
        int reps = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        WebServer server = WebServer.builder()
            .host("127.0.0.1").port(0)
            .connectionOptions(o -> o.tcpNoDelay(true))
            .routing(r -> r.get("/plain", (req, res) -> res.send("ok")))
            .build().start();
        WebClient client = WebClient.builder().build();
        URI uri = URI.create("http://127.0.0.1:" + server.port() + "/plain");
        for (int w = 0; w < 3; w++) pass(client, uri, n);
        for (int t = 0; t < 3; t++) {
            long sum = 0, t0 = System.nanoTime();
            for (int r = 0; r < reps; r++) sum += pass(client, uri, n);
            long ns = System.nanoTime() - t0;
            System.out.println("helidon GET /plain  " + (ns * 1000 / ((long) n * reps)) + " ps/elem  sum=" + (sum / reps));
        }
        server.stop();
        System.exit(0);
    }

    private static long pass(WebClient client, URI uri, int n) {
        long s = 0;
        for (int i = 0; i < n; i++) {
            try (HttpClientResponse res = client.method(Method.GET).uri(uri).readTimeout(Duration.ofMillis(30000)).request()) {
                s += res.status().code();
                res.entity().as(String.class);
            }
        }
        return s;
    }
}
