package com.mezze.testing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * A child process's standard output, read so the caller's time limit always holds.
 *
 * Reading the output to its end before {@code waitFor(limit)} waits with no limit at
 * all: the read returns only when the stream closes, so a child that stalls — or one
 * that exits leaving a process it started holding the stream — hangs the test JVM
 * instead of failing it. Here the output is read on its own thread while the caller
 * waits on the process, and both waits are bounded.
 */
public final class ChildOutput {
    private ChildOutput() {}

    /** How long, after the child exits, its output may stay open (a process it started holding it). */
    private static final long DEFAULT_GRACE_MS = 30_000;

    public static String within(Process p, long limit, TimeUnit unit, String what) {
        return within(p, limit, unit, DEFAULT_GRACE_MS, what);
    }

    /**
     * Waits up to {@code limit} for {@code p} to exit and returns its standard output.
     * If it does not exit, it and every process it started are killed and the test fails
     * with {@code what} and the output so far; so it does if the output is still open
     * {@code graceMs} after the exit.
     */
    public static String within(Process p, long limit, TimeUnit unit, long graceMs, String what) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> copy(p.getInputStream(), buf), "child-output-" + p.pid());
        reader.setDaemon(true);
        reader.start();
        boolean exited;
        try {
            exited = p.waitFor(limit, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            killTree(p);
            throw new AssertionError(what + " (interrupted while waiting)", e);
        }
        if (!exited) {
            killTree(p);
            join(reader, 10_000);
            throw new AssertionError(what + " (still running after " + limit + " " + unit.name().toLowerCase()
                + "; killed). Its output so far:\n" + text(buf));
        }
        join(reader, graceMs);
        if (reader.isAlive()) {
            killTree(p);
            throw new AssertionError(what + " (it exited, but a process it started still holds its output open"
                + " " + graceMs + " ms later). Its output so far:\n" + text(buf));
        }
        return text(buf);
    }

    private static void copy(InputStream in, ByteArrayOutputStream out) {
        byte[] b = new byte[8192];
        try (in) {
            for (int n; (n = in.read(b)) >= 0; ) synchronized (out) { out.write(b, 0, n); }
        } catch (IOException ignored) {
            // the stream was closed under us (the process was killed); what was read is kept
        }
    }

    private static String text(ByteArrayOutputStream buf) {
        synchronized (buf) { return buf.toString(StandardCharsets.UTF_8); }
    }

    private static void join(Thread t, long ms) {
        try { t.join(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void killTree(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }
}
