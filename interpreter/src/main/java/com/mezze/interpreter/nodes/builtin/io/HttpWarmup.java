package com.mezze.interpreter.nodes.builtin.io;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Brings Helidon up on a thread of its own as soon as a program is known to
 * start a server or create a client — so the first {@code serve} / request
 * finds it initialised instead of paying for it on the program's thread.
 *
 * Measured on the server smoke app: Helidon's global service registry (service
 * discovery, metadata parsing), its routing classes and the web client's default
 * TLS context were ~40% of the program thread's time before its first output.
 * Each step here is one the program's own call makes first thing, is idempotent
 * and thread-safe (lazy values, class initialisation, JSSE's caches), and has no
 * effect a program can see: no socket, no thread pool, no logging configuration
 * (that stays with the natives, which set it before Helidon runs).
 *
 * Started by NativeDispatch when the native that needs it is first looked up —
 * by the start's scan of what the performers call, or by the bytecode compiler.
 */
public final class HttpWarmup {
    private HttpWarmup() {}

    private static final AtomicBoolean SERVER = new AtomicBoolean();
    private static final AtomicBoolean CLIENT = new AtomicBoolean();

    /** Ahead of {@code __native_http_server_start}. */
    public static void server() {
        if (!SERVER.compareAndSet(false, true)) return;
        start("mezze-warm-http-server", () -> {
            io.helidon.service.registry.GlobalServiceRegistry.registry();
            io.helidon.webserver.http.HttpRouting.builder();
        });
    }

    /** Ahead of {@code __native_http_client_create}. */
    public static void client() {
        if (!CLIENT.compareAndSet(false, true)) return;
        start("mezze-warm-http-client", () -> {
            io.helidon.service.registry.GlobalServiceRegistry.registry();
            io.helidon.webclient.api.WebClient.builder().build();
        });
    }

    private static void start(String name, Runnable work) {
        Thread t = new Thread(() -> {
            // A warm-up that fails changes nothing: the native does the same work itself.
            try { work.run(); } catch (Throwable ignored) { }
        }, name);
        t.setDaemon(true);
        t.start();
    }
}
