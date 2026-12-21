package com.mezze.testing;

import org.junit.jupiter.api.Timeout;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

import java.io.IOException;
import java.io.PrintStream;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A test that runs past its time limit names itself, with every thread of the test JVM.
 *
 * <p>JUnit's own limit ({@code junit.jupiter.execution.timeout.default}, or a test's {@code @Timeout}) runs the test on
 * its own thread and INTERRUPTS it when the time is up; the failure is reported only once the test returns. A test
 * blocked where an interrupt does not reach (reading a child process's output, a socket, a busy loop) never returns, so
 * the suite hangs with no output until something kills it — a whole gate's {@code :cli:test} sat silent for 50 minutes
 * that way. Nor does JUnit limit a {@code @TestFactory}'s dynamic tests at all.
 *
 * <p>This listener watches every running test. Past its limit plus {@link #GRACE_MS} it writes a thread dump of this
 * JVM, naming the test, to stderr (the test report's output) and to a file under {@code mezze.test.hangDir}, which
 * survives the JVM being killed. Still running {@link #HALT_MS} after that, it dumps again and halts the JVM, so the
 * build fails in minutes with the test named instead of hanging until a gate's own timeout.
 *
 * <p>Registered for every module's tests by the root build (a {@code TestExecutionListener} service). Off while a
 * debugger is attached, as JUnit's {@code disabled_on_debug} mode does.
 */
public final class HangWatchdog implements TestExecutionListener {

    static final long GRACE_MS = Long.getLong("mezze.test.hang.graceMs", 30_000L);
    static final long HALT_MS = Long.getLong("mezze.test.hang.haltMs", 60_000L);
    private static final long FALLBACK_LIMIT_MS = 120_000L;

    private static final class Running {
        final long started = System.nanoTime();
        final long limitMs;
        boolean dumped;

        Running(long limitMs) { this.limitMs = limitMs; }
    }

    private final Map<TestIdentifier, Running> running = new ConcurrentHashMap<>();
    private volatile Thread watcher;
    private final boolean disabled = debugging() || Boolean.getBoolean("mezze.test.hang.disabled");

    @Override
    public void testPlanExecutionStarted(TestPlan plan) {
        if (disabled) return;
        Thread t = new Thread(this::watch, "mezze-hang-watchdog");
        t.setDaemon(true);
        watcher = t;
        t.start();
    }

    @Override
    public void testPlanExecutionFinished(TestPlan plan) {
        Thread t = watcher;
        watcher = null;
        if (t != null) t.interrupt();
    }

    @Override
    public void executionStarted(TestIdentifier id) {
        if (!disabled && id.isTest()) running.put(id, new Running(limitOf(id)));
    }

    @Override
    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
        running.remove(id);
    }

    @Override
    public void executionSkipped(TestIdentifier id, String reason) {
        running.remove(id);
    }

    private void watch() {
        while (watcher == Thread.currentThread()) {
            try {
                Thread.sleep(1_000L);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime();
            for (Map.Entry<TestIdentifier, Running> e : running.entrySet()) {
                Running r = e.getValue();
                long ranMs = (now - r.started) / 1_000_000L;
                if (!r.dumped && ranMs > r.limitMs + GRACE_MS) {
                    r.dumped = true;
                    dump(e.getKey(), ranMs, r.limitMs, "still running past its time limit");
                } else if (r.dumped && ranMs > r.limitMs + GRACE_MS + HALT_MS) {
                    dump(e.getKey(), ranMs, r.limitMs, "still running; halting the test JVM so the build fails here");
                    System.err.flush();
                    Runtime.getRuntime().halt(97);
                }
            }
        }
    }

    /** The test's limit: its own {@code @Timeout} or its class's, else the module's default. */
    static long limitOf(TestIdentifier id) {
        Timeout t = null;
        if (id.getSource().orElse(null) instanceof MethodSource m) {
            try {
                t = m.getJavaMethod().getAnnotation(Timeout.class);
                for (Class<?> c = m.getJavaClass(); t == null && c != null; c = c.getEnclosingClass()) t = c.getAnnotation(Timeout.class);
            } catch (RuntimeException | LinkageError ignored) {
                // a source that no longer resolves: the default applies
            }
        }
        if (t != null && t.value() > 0) return Math.max(1L, t.unit().toMillis(t.value()));
        return parseDuration(System.getProperty("junit.jupiter.execution.timeout.default"));
    }

    private static final Pattern DURATION = Pattern.compile("\\s*(\\d+)\\s*(ns|\\u03bcs|us|ms|s|m|h|d)?\\s*", Pattern.CASE_INSENSITIVE);

    /** A duration as JUnit writes one: {@code 120s}, {@code 5 m}, {@code 500ms}; seconds when no unit is given. */
    static long parseDuration(String text) {
        if (text == null) return FALLBACK_LIMIT_MS;
        Matcher m = DURATION.matcher(text);
        if (!m.matches()) return FALLBACK_LIMIT_MS;
        long n = Long.parseLong(m.group(1));
        String unit = m.group(2) == null ? "s" : m.group(2).toLowerCase();
        return switch (unit) {
            case "ns" -> Math.max(1L, n / 1_000_000L);
            case "\u03bcs", "us" -> Math.max(1L, n / 1_000L);
            case "ms" -> n;
            case "m" -> n * 60_000L;
            case "h" -> n * 3_600_000L;
            case "d" -> n * 86_400_000L;
            default -> n * 1_000L;
        };
    }

    private static void dump(TestIdentifier id, long ranMs, long limitMs, String what) {
        StringBuilder out = new StringBuilder();
        out.append("\n==== HANG: ").append(id.getDisplayName()).append(" [").append(id.getUniqueId()).append("]\n")
            .append("==== ").append(what).append(": ran ").append(ranMs / 1000).append(" s, limit ")
            .append(limitMs / 1000).append(" s. Every thread of this test JVM:\n\n");
        ThreadInfo[] all = ManagementFactory.getThreadMXBean().dumpAllThreads(true, true);
        for (ThreadInfo info : all) appendThread(out, info);
        out.append("==== end of hang dump\n");
        String text = out.toString();
        PrintStream err = System.err;
        err.print(text);
        String dir = System.getProperty("mezze.test.hangDir");
        if (dir != null) {
            try {
                Path d = Path.of(dir);
                Files.createDirectories(d);
                String name = id.getDisplayName().replaceAll("[^A-Za-z0-9._-]+", "_");
                if (name.length() > 80) name = name.substring(0, 80);
                Path f = d.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-" + name + ".txt");
                Files.writeString(f, text, StandardCharsets.UTF_8);
                err.println("==== hang dump written to " + f);
                // The list above has platform threads only; a task on a virtual thread (every Loom task,
                // every fiber worker) shows only as its carrier. The JDK's own dump has them all.
                Path v = d.resolve(f.getFileName().toString().replace(".txt", ".vthreads.txt"));
                ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class)
                    .dumpThreads(v.toAbsolutePath().toString(), com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat.TEXT_PLAIN);
                err.println("==== every thread, virtual ones included, written to " + v);
            } catch (IOException | RuntimeException e) {
                err.println("==== hang dump not written to " + dir + ": " + e);
            }
        }
        err.flush();
    }

    /** One thread as {@code jstack} shows it, its whole stack: [ThreadInfo.toString] stops at eight frames. */
    private static void appendThread(StringBuilder out, ThreadInfo info) {
        out.append('"').append(info.getThreadName()).append("\" #").append(info.getThreadId());
        if (info.isDaemon()) out.append(" daemon");
        out.append(' ').append(info.getThreadState());
        if (info.getLockName() != null) out.append(" on ").append(info.getLockName());
        if (info.getLockOwnerName() != null) out.append(" owned by \"").append(info.getLockOwnerName()).append("\" #").append(info.getLockOwnerId());
        if (info.isSuspended()) out.append(" (suspended)");
        if (info.isInNative()) out.append(" (in native)");
        out.append('\n');
        StackTraceElement[] stack = info.getStackTrace();
        MonitorInfo[] monitors = info.getLockedMonitors();
        for (int i = 0; i < stack.length; i++) {
            out.append("\tat ").append(stack[i]).append('\n');
            for (MonitorInfo mi : monitors) if (mi.getLockedStackDepth() == i) out.append("\t- locked ").append(mi).append('\n');
        }
        LockInfo[] syncs = info.getLockedSynchronizers();
        if (syncs.length > 0) {
            out.append("\tLocked synchronizers:\n");
            for (LockInfo li : syncs) out.append("\t- ").append(li).append('\n');
        }
        out.append('\n');
    }

    private static boolean debugging() {
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (arg.startsWith("-agentlib:jdwp") || arg.startsWith("-Xrunjdwp")) return true;
        }
        return false;
    }
}
