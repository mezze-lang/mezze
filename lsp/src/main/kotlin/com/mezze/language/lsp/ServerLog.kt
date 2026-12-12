package com.mezze.language.lsp

import com.google.gson.JsonObject
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The language server's own log: one file per run, in a directory the editor does not own.
 *
 * Why it exists. An editor shows a server's stderr only some of the time, in a panel most people never open, and not at all
 * when the process is gone. A server that died left nothing: no stack, no sign of what it was doing, not even whether the
 * editor had asked it to stop. This writes, to disk and flushed on every line so a kill cannot lose it:
 *  - a boot banner (version, pid, java, memory, working directory);
 *  - every uncaught exception on any thread, with its stack, the thread, the heap, and the requests in flight and just before;
 *  - what the server printed to stderr (a copy, the original still goes where it did);
 *  - warnings lsp4j itself reports when a request handler throws;
 *  - a heartbeat with heap use and the request in flight, so a death the process never saw (the OS killing it for memory)
 *    still shows the trend before it;
 *  - how the run ended: `exit` received, `shutdown` without `exit`, a signal, or none of them.
 *
 * Nothing here may break the server. Every write is guarded, a full or unwritable disk is reported once on the real stderr
 * and then ignored, and stdout, which belongs to the protocol, is never touched.
 */
class ServerLog private constructor(
    val file: Path,
    private val out: BufferedWriter,
    private val pid: Long,
    private val maxBytes: Long,
    /** The real stderr, kept for this class's own complaints so they do not loop through the tee. */
    private val realErr: PrintStream,
) {
    private val lock = Any()
    private var written = 0L
    private var full = false
    private var complained = false
    private val startedNanos = System.nanoTime()
    private val recent = ArrayDeque<String>()
    private val inFlight = ConcurrentHashMap<String, Pair<String, Long>>()
    private val finished = AtomicBoolean(false)
    private val messages = java.util.concurrent.atomic.AtomicLong()
    private var heartbeatAt = 0L

    @Volatile var shutdownSeen = false
        private set
    @Volatile var exitSeen = false
        private set

    // ---- writing --------------------------------------------------------------------------------------------------------

    private fun stamp(): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(OffsetDateTime.now())

    /** One line. [force] is for the lines that explain a death, which are written even when the file is full. */
    internal fun write(level: String, text: String, force: Boolean = false) {
        synchronized(lock) {
            if (full && !force) return
            try {
                val line = "${stamp()} $level [${Thread.currentThread().name}] $text\n"
                out.write(line)
                out.flush()
                written += line.length
                if (!force && written > maxBytes) {
                    full = true
                    out.write("${stamp()} WARN log full at ${maxBytes / 1024} KB: further lines are dropped; a crash and the shutdown are still written\n")
                    out.flush()
                }
            } catch (e: IOException) {
                if (!complained) {
                    complained = true
                    realErr.println("[mezze-lsp] cannot write ${file}: ${e.message}")
                }
            }
        }
    }

    fun info(text: String) = write("INFO", text)

    fun warn(text: String, t: Throwable? = null) = write("WARN", if (t == null) text else "$text\n${trimmed(t)}")

    // ---- requests -------------------------------------------------------------------------------------------------------

    /** Every JSON-RPC message that passes: kept in a short ring, and requests are tracked until their response. */
    fun observe(msg: Message) {
        try {
            // The server's own log lines to the editor would fill the ring and push out the requests that matter.
            if (msg is NotificationMessage && msg.method == "window/logMessage") return
            messages.incrementAndGet()
            when (msg) {
                is RequestMessage -> {
                    val note = "${msg.method}${uriOf(msg.params)?.let { " $it" } ?: ""}"
                    remember("request ${msg.id} $note")
                    inFlight[msg.id.toString()] = note to System.nanoTime()
                    if (msg.method == "shutdown") shutdownSeen = true
                }
                is NotificationMessage -> {
                    remember("notify ${msg.method}${uriOf(msg.params)?.let { " $it" } ?: ""}")
                    if (msg.method == "exit") exitSeen = true
                }
                is ResponseMessage -> {
                    val started = inFlight.remove(msg.id.toString())
                    val took = started?.let { (System.nanoTime() - it.second) / 1_000_000 }
                    val error = msg.error
                    remember("response ${msg.id}${took?.let { " ${it}ms" } ?: ""}${error?.let { " ERROR ${it.message}" } ?: ""}")
                    if (error != null) warn("request ${msg.id} (${started?.first ?: "?"}) failed: ${error.message}")
                }
            }
        } catch (_: Throwable) {
            // observing a message must never be able to fail it
        }
    }

    private fun remember(line: String) = synchronized(recent) {
        recent.addLast("${stamp()} $line")
        while (recent.size > RECENT) recent.removeFirst()
    }

    private fun uriOf(params: Any?): String? =
        ((params as? JsonObject)?.getAsJsonObject("textDocument")?.get("uri"))?.asString?.substringAfterLast('/')

    // ---- failures -------------------------------------------------------------------------------------------------------

    /** An uncaught throwable: what it was, where, what the process looked like, and what it was doing. */
    fun crash(where: String, thread: Thread?, t: Throwable) {
        val sb = StringBuilder()
        sb.append("=== CRASH: ").append(where).append(" ===\n")
        sb.append("thread: ").append(thread?.name ?: Thread.currentThread().name).append('\n')
        sb.append(trimmed(t)).append('\n')
        sb.append(memory()).append('\n')
        sb.append(activity())
        sb.append("=== end of crash ===")
        write("FATAL", sb.toString(), force = true)
    }

    private fun activity(): String {
        val sb = StringBuilder()
        val now = System.nanoTime()
        val flying = inFlight.entries.toList().take(10)
        sb.append("in flight (").append(inFlight.size).append("):")
        if (flying.isEmpty()) sb.append(" none\n") else {
            sb.append('\n')
            for ((id, v) in flying) sb.append("  ").append(id).append(' ').append(v.first).append(" for ").append((now - v.second) / 1_000_000).append("ms\n")
        }
        val last = synchronized(recent) { recent.toList() }
        sb.append("last ").append(last.size).append(" messages, oldest first:\n")
        for (l in last) sb.append("  ").append(l).append('\n')
        return sb.toString()
    }

    private fun memory(): String {
        val r = Runtime.getRuntime()
        val mb = { n: Long -> n / (1024 * 1024) }
        return "heap: ${mb(r.totalMemory() - r.freeMemory())} MB used of ${mb(r.maxMemory())} MB max; threads: ${Thread.getAllStackTraces().size}; " +
            "uptime: ${(System.nanoTime() - startedNanos) / 1_000_000_000}s"
    }

    /**
     * A line with the process's vital signs; the last one before a silent death (the OS killing it for memory leaves nothing else)
     * shows its trend. Only when messages have passed since the last one: an idle server writes nothing, so a log that sits open
     * all day does not fill with identical lines.
     */
    fun heartbeat() {
        val seen = messages.get()
        if (seen == heartbeatAt && inFlight.isEmpty()) return
        heartbeatAt = seen
        val last = synchronized(recent) { recent.lastOrNull() }
        write("INFO", "heartbeat ${memory()}; in flight: ${inFlight.size}${last?.let { "; last: ${it.substringAfter(' ')}" } ?: ""}")
    }

    /** How the run ended. Once only: a hook, a signal and the end of the listener may all arrive. */
    fun shutdown(reason: String) {
        if (!finished.compareAndSet(false, true)) return
        val how = when {
            exitSeen -> "clean: the editor sent exit"
            shutdownSeen -> "the editor sent shutdown but never exit: it went away, or killed us, after asking us to stop"
            else -> "NO shutdown or exit request was received. The editor closed our input, a signal arrived, or the process died. " +
                "If this was not expected, the heartbeat and the messages below show what it was doing."
        }
        write("INFO", if (exitSeen) "ended ($reason): $how" else "ended ($reason): $how\n${memory()}\n${activity()}", force = true)
        synchronized(lock) { try { out.flush(); out.close() } catch (_: IOException) { } }
    }

    // ---- installing the hooks -------------------------------------------------------------------------------------------

    /**
     * Take over what a crashed server would otherwise lose: uncaught exceptions, the stderr stream, lsp4j's own warnings, a
     * shutdown hook, TERM/HUP/INT, and a heartbeat. Call once, in the process that IS the server (not in a test).
     */
    fun install(version: String, args: List<String>, heartbeatMillis: Long = 300_000) {
        banner(version, args)
        installUncaughtHandler()
        installStderrCopy()
        installLsp4jWarnings()
        Runtime.getRuntime().addShutdownHook(Thread({ shutdown("process exit") }, "mezze-lsp-log-shutdown"))
        // The native build disables the runtime's own exit handlers, so a signal ends the process with no hook run: take them.
        for ((name, code) in listOf("TERM" to 143, "HUP" to 129, "INT" to 130)) {
            try {
                sun.misc.Signal.handle(sun.misc.Signal(name)) {
                    write("WARN", "received SIG$name", force = true)
                    shutdown("SIG$name")
                    System.exit(code)
                }
            } catch (_: Throwable) {
                // not available on this platform: the shutdown hook still covers a normal exit
            }
        }
        if (heartbeatMillis > 0) {
            Thread {
                while (!finished.get()) {
                    try { Thread.sleep(heartbeatMillis) } catch (_: InterruptedException) { return@Thread }
                    heartbeat()
                }
            }.apply { isDaemon = true; name = "mezze-lsp-heartbeat"; start() }
        }
    }

    /** Any thread that dies of an exception or an error is written down before the default handling runs. */
    internal fun installUncaughtHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            crash("uncaught exception", thread, t)
            previous?.uncaughtException(thread, t)
        }
    }

    /** What is printed to stderr from now on also goes to the log. */
    internal fun installStderrCopy() {
        System.setErr(PrintStream(LineTee(realErr, this), true, StandardCharsets.UTF_8))
    }

    /** lsp4j reports a handler that threw as a warning on its own logger; those go to the log too. */
    internal fun installLsp4jWarnings() {
        java.util.logging.Logger.getLogger("org.eclipse.lsp4j").addHandler(object : java.util.logging.Handler() {
            override fun publish(r: java.util.logging.LogRecord) {
                if (r.level.intValue() >= java.util.logging.Level.WARNING.intValue()) warn("lsp4j: ${r.message}", r.thrown)
            }
            override fun flush() {}
            override fun close() {}
        })
    }

    private fun banner(version: String, args: List<String>) {
        val cwd = Paths.get("").toAbsolutePath()
        write(
            "INFO",
            "Mezze Language Server $version pid $pid; java ${System.getProperty("java.version")} (${System.getProperty("java.vm.name")}); " +
                "${System.getProperty("os.name")} ${System.getProperty("os.arch")}; cwd $cwd; args $args; ${memory()}",
        )
        // A native crash report is written by the dead process next to where it ran, where nobody looks.
        val reports = try {
            Files.list(cwd).use { s -> s.filter { it.fileName.toString().let { n -> n.startsWith("svm_err_") || n.startsWith("hs_err_pid") } }.toList() }
        } catch (_: Throwable) { emptyList() }
        for (r in reports) write("WARN", "a fatal-error report from an earlier run is at $r")
    }

    /** Copies what is written to stderr into the log, line by line, and still passes it on. */
    private class LineTee(private val real: PrintStream, private val log: ServerLog) : OutputStream() {
        private val line = ByteArrayOutputStream()

        @Synchronized override fun write(b: Int) {
            real.write(b)
            if (b == '\n'.code) emit() else line.write(b)
        }

        @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) write(b[i].toInt())
        }

        @Synchronized override fun flush() = real.flush()

        private fun emit() {
            val text = line.toString(StandardCharsets.UTF_8).trimEnd('\r')
            line.reset()
            if (text.isNotEmpty() && !text.startsWith("[mezze-lsp] booting")) log.write("STDERR", text)
        }
    }

    companion object {
        /** Messages kept for a crash to show what came before it. */
        const val RECENT = 40
        const val MAX_FILES = 10
        const val MAX_BYTES = 5L * 1024 * 1024

        /** `MEZZE_LSP_LOG_DIR`, else `<MEZZE_HOME or ~/.mezze>/logs/lsp`. */
        fun defaultDir(env: (String) -> String? = System::getenv, home: String = System.getProperty("user.home")): Path =
            env("MEZZE_LSP_LOG_DIR")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
                ?: Paths.get(env("MEZZE_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.mezze", "logs", "lsp")

        /** The newest log in [dir], or null. */
        fun latest(dir: Path): Path? = try {
            Files.list(dir).use { s -> s.filter { it.fileName.toString().let { n -> n.startsWith("lsp-") && n.endsWith(".log") } }.toList() }
                .maxByOrNull { it.fileName.toString() }
        } catch (_: IOException) { null }

        /** Opens this run's log in the default place, or null when it cannot be (said once on stderr): never a reason not to serve. */
        fun openDefault(): ServerLog? = if (System.getenv("MEZZE_LSP_LOG") == "off") null else open(defaultDir())

        fun open(dir: Path, pid: Long = ProcessHandle.current().pid(), maxFiles: Int = MAX_FILES, maxBytes: Long = MAX_BYTES): ServerLog? {
            val realErr = System.err
            return try {
                Files.createDirectories(dir)
                prune(dir, maxFiles - 1)
                val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(OffsetDateTime.now())
                val file = dir.resolve("lsp-$stamp-pid$pid.log")
                val out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                ServerLog(file, out, pid, maxBytes, realErr)
            } catch (e: Throwable) {
                realErr.println("[mezze-lsp] no crash log: cannot use $dir (${e.message})")
                null
            }
        }

        /** Keeps the [keep] newest `lsp-*.log` files and removes the rest. */
        internal fun prune(dir: Path, keep: Int) {
            val old = try {
                Files.list(dir).use { s -> s.filter { it.fileName.toString().let { n -> n.startsWith("lsp-") && n.endsWith(".log") } }.toList() }
            } catch (_: IOException) { return }
            for (f in old.sortedBy { it.fileName.toString() }.dropLast(keep.coerceAtLeast(0))) {
                try { Files.deleteIfExists(f) } catch (_: IOException) { }
            }
        }

        /** A stack trace with its causes, long ones (a stack overflow is a thousand lines) cut to the ends. */
        internal fun trimmed(t: Throwable, head: Int = 60, tail: Int = 20): String {
            val lines = StringWriter().also { t.printStackTrace(PrintWriter(it)) }.toString().lines()
            return if (lines.size <= head + tail) lines.joinToString("\n")
            else (lines.take(head) + "\t... ${lines.size - head - tail} more lines ..." + lines.takeLast(tail)).joinToString("\n")
        }
    }
}
