import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;

/**
 * REAL-I/O comparands for the real-I/O Mezze cases (USER 2026-12-21: "use real io for benchmarks too").
 * Each kernel does the same I/O as its Mezze twin, per element, and prints ps per element like the
 * Mezze harness (three timed passes after three warm-up passes).
 *
 *   java -cp bench/java[:<a built Mezze jar for org.sqlite>] IoBaseline <kernel> <n> <reps>
 *
 *   fs (bench/cases/filesystemopsio, LocalFileSystem):
 *     1 write_text   Files.writeString(dir/x, "e")            2 read_text   Files.readString(dir/x)
 *     3 exists       Files.exists(dir/x)                       4 append_text  APPEND "e" to dir/x
 *   tcp (bench/cases/netio): an echo server thread on 127.0.0.1:0
 *     5 round trip   16 bytes on one open socket               6 connect+rt  connect, 16 bytes, close
 *   http (bench/cases/httpio): com.sun.net.httpserver on 127.0.0.1:0 — NOT Helidon; the client is the JDK's
 *     7 GET /plain   java.net.http.HttpClient (HTTP/1.1, kept-alive)
 *   sqlite (bench/cases/dbio): JDBC on a FILE (driver: org.sqlite from the Mezze jar on the classpath)
 *     8 insert, one tx   9 point select   10 select all (per row)   11 insert autocommit
 */
public final class IoBaseline {

    interface Pass { long run(int n) throws Exception; }

    public static void main(String[] args) throws Exception {
        int k = Integer.parseInt(args[0]);
        int n = Integer.parseInt(args[1]);
        int reps = args.length > 2 ? Integer.parseInt(args[2]) : 5;
        Path dir = Paths.get(".fsio-java");
        Files.createDirectories(dir);
        Pass p;
        String label;
        AutoCloseable cleanup = () -> {};
        switch (k) {
            case 1 -> { label = "1 write_text"; p = m -> { long s = 0; for (int i = 0; i < m; i++) { Files.writeString(dir.resolve(Integer.toString(i)), "e"); s++; } return s; }; }
            case 2 -> { label = "2 read_text";
                for (int i = 0; i < n; i++) Files.writeString(dir.resolve(Integer.toString(i)), "e");
                p = m -> { long s = 0; for (int i = 0; i < m; i++) s += Files.readString(dir.resolve(Integer.toString(i))).length(); return s; }; }
            case 3 -> { label = "3 exists"; p = m -> { long s = 0; for (int i = 0; i < m; i++) if (Files.exists(dir.resolve(Integer.toString(i)))) s++; return s; }; }
            case 4 -> { label = "4 append_text"; p = m -> { long s = 0; for (int i = 0; i < m; i++) { Files.writeString(dir.resolve(Integer.toString(i)), "e", StandardOpenOption.CREATE, StandardOpenOption.APPEND); s++; } return s; }; }
            // What Mezze's `exists` / `read_text` do underneath (the stat native reads full attributes):
            case 12 -> { label = "12 readAttributes (present)";
                for (int i = 0; i < n; i++) Files.writeString(dir.resolve(Integer.toString(i)), "e");
                p = m -> { long s = 0; for (int i = 0; i < m; i++) s += Files.readAttributes(dir.resolve(Integer.toString(i)), java.nio.file.attribute.BasicFileAttributes.class).size(); return s; }; }
            case 13 -> { label = "13 readAttributes (missing, throws)";
                p = m -> { long s = 0; for (int i = 0; i < m; i++) { try { Files.readAttributes(dir.resolve("missing" + i), java.nio.file.attribute.BasicFileAttributes.class); } catch (NoSuchFileException e) { s++; } } return s; }; }
            case 14 -> { label = "14 readAllBytes + UTF-8 decode";
                for (int i = 0; i < n; i++) Files.writeString(dir.resolve(Integer.toString(i)), "e");
                p = m -> { long s = 0; for (int i = 0; i < m; i++) s += new String(Files.readAllBytes(dir.resolve(Integer.toString(i))), StandardCharsets.UTF_8).length(); return s; }; }
            case 5, 6 -> {
                ServerSocket ss = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Thread t = new Thread(() -> { try { while (true) { Socket c = ss.accept(); c.setTcpNoDelay(true);
                    Thread.ofVirtual().start(() -> { try (c) { InputStream in = c.getInputStream(); OutputStream out = c.getOutputStream();
                        byte[] b = new byte[65536]; int r; while ((r = in.read(b)) > 0) { out.write(b, 0, r); out.flush(); } } catch (IOException ignored) {} }); } }
                    catch (IOException ignored) {} });
                t.setDaemon(true); t.start();
                int port = ss.getLocalPort();
                byte[] payload = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
                if (k == 5) {
                    Socket c = new Socket(InetAddress.getLoopbackAddress(), port); c.setTcpNoDelay(true);
                    InputStream in = c.getInputStream(); OutputStream out = c.getOutputStream(); byte[] b = new byte[65536];
                    label = "5 tcp round trip";
                    p = m -> { long s = 0; for (int i = 0; i < m; i++) { out.write(payload); out.flush(); s += in.read(b); } return s; };
                    cleanup = () -> { c.close(); ss.close(); };
                } else {
                    label = "6 tcp connect+rt";
                    p = m -> { long s = 0; byte[] b = new byte[65536]; for (int i = 0; i < m; i++) {
                        // As Mezze's NativeTcp: tcpNoDelay, then connect WITH the config's 10 s timeout (a
                        // timed connect goes non-blocking + poll in NioSocketImpl, unlike new Socket(addr, port)).
                        try (Socket c = new Socket()) { c.setTcpNoDelay(true); c.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 10000);
                            c.getOutputStream().write(payload); c.getOutputStream().flush(); s += c.getInputStream().read(b); } } return s; };
                    cleanup = ss::close;
                }
            }
            case 7 -> {
                com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
                srv.createContext("/plain", ex -> { byte[] body = "ok".getBytes(); ex.sendResponseHeaders(200, body.length); try (var o = ex.getResponseBody()) { o.write(body); } });
                srv.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
                srv.start();
                HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + srv.getAddress().getPort() + "/plain")).GET().build();
                label = "7 http GET";
                p = m -> { long s = 0; for (int i = 0; i < m; i++) s += client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode(); return s; };
                cleanup = () -> srv.stop(0);
            }
            case 8, 9, 10, 11 -> {
                Connection c = DriverManager.getConnection("jdbc:sqlite:dbio_java.db");
                try (Statement st = c.createStatement()) { st.execute("create table if not exists t (id integer primary key, name text, score integer)"); st.execute("delete from t"); }
                PreparedStatement ins = c.prepareStatement("insert into t (id, name, score) values (?, ?, ?)");
                Pass fill = m -> { c.setAutoCommit(false); for (int i = 0; i < m; i++) { ins.setInt(1, i); ins.setString(2, "name"); ins.setInt(3, i * 3); ins.executeUpdate(); } c.commit(); c.setAutoCommit(true); return m; };
                if (k == 8) { label = "8 sqlite insert tx"; p = m -> { long r = fill.run(m); try (Statement st = c.createStatement()) { st.execute("delete from t"); } return r; }; }
                else if (k == 9) { fill.run(n); PreparedStatement q = c.prepareStatement("select score from t where id = ?");
                    label = "9 sqlite point select"; p = m -> { long s = 0; for (int i = 0; i < m; i++) { q.setInt(1, i); try (ResultSet rs = q.executeQuery()) { if (rs.next()) s += rs.getLong(1); } } return s; }; }
                else if (k == 10) { fill.run(n); PreparedStatement q = c.prepareStatement("select id, name, score from t");
                    label = "10 sqlite select all"; p = m -> { long s = 0; try (ResultSet rs = q.executeQuery()) { while (rs.next()) { rs.getLong(1); rs.getString(2); rs.getLong(3); s++; } } return s; }; }
                else { label = "11 sqlite insert autocommit"; p = m -> { for (int i = 0; i < m; i++) { ins.setInt(1, i); ins.setString(2, "name"); ins.setInt(3, i * 3); ins.executeUpdate(); }
                    try (Statement st = c.createStatement()) { st.execute("delete from t"); } return m; }; }
                cleanup = c::close;
            }
            default -> throw new IllegalArgumentException("no such kernel " + k);
        }
        for (int w = 0; w < 3; w++) p.run(n);
        for (int t = 0; t < 3; t++) {
            long sum = 0, t0 = System.nanoTime();
            for (int r = 0; r < reps; r++) sum += p.run(n);
            long ns = System.nanoTime() - t0;
            System.out.println(label + "  " + (ns * 1000 / ((long) n * reps)) + " ps/elem  sum=" + (sum / reps));
        }
        cleanup.close();
        System.exit(0);
    }
}
