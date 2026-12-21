package com.mezze.language.cli.commands

import com.mezze.language.langservice.printing.ParseErrorFormatter
import com.mezze.language.truffleir.functionHashes
import com.mezze.wire.Bye
import com.mezze.wire.Evict
import com.mezze.wire.Exited
import com.mezze.wire.Hello
import com.mezze.wire.Interrupt
import com.mezze.wire.Load
import com.mezze.wire.Loaded
import com.mezze.wire.MessageType
import com.mezze.wire.ProtocolError
import com.mezze.wire.Quit
import com.mezze.wire.Reject
import com.mezze.wire.Started
import com.mezze.wire.StderrData
import com.mezze.wire.StdoutData
import com.mezze.wire.Welcome
import com.mezze.wire.WireFrame
import com.mezze.wire.WireFrameCodec
import com.mezze.wire.WireProtocol
import com.mezze.wire.WireProtocolException
import com.mezze.language.cli.JvmLauncher
import com.mezze.language.codebase.SQLiteMezzeStore
import com.mezze.language.parser.MezzeParser
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedLetDecl
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import java.io.OutputStream

/**
 * Parent-side client of the Mezze wire protocol v1. See
 * `docs/wire-protocol/00-design.md` for the design.
 *
 * Flow:
 *   1. native mez parses + typechecks + lowers the user app.
 *   2. Serializes the closure + meta to CBOR files under `.mez/run/`.
 *   3. Spawns a JVM child running [com.mezze.interpreter.standalone.RuntimeServer].
 *   4. HELLO/WELCOME handshake → caps negotiated.
 *   5. Sends LOAD (and EVICT for hot-reload); streams STDOUT_DATA /
 *      STDERR_DATA frames back to the user's terminal; waits for EXITED.
 *   6. On exit (one-shot) or Ctrl-C (watch): sends QUIT, waits for BYE.
 *
 * Exit code propagation: [Exited.code] becomes the parent's exit code
 * for one-shot runs, surfaced as a status line in watch mode.
 *
 * Ctrl-C handling: parent installs a SIGINT handler that sends
 * INTERRUPT to the child; the runtime cancels the active run cleanly,
 * sends EXITED with reason="interrupted".
 */
object WireRunner {

    /** Capabilities the parent claims. Negotiated with server's set. */
    internal val ADVERTISED_CAPABILITIES = listOf(
        WireProtocol.Capability.CORE,
        WireProtocol.Capability.EXIT_CODE,
        WireProtocol.Capability.INTERRUPT,
        WireProtocol.Capability.STRUCTURED_ERRORS,
        WireProtocol.Capability.STDIN,
        WireProtocol.Capability.STDERR_FRAMES,
        // Claimed by every session, not only `mez eval`: capabilities are
        // negotiated once at handshake, and the agreed set is the intersection —
        // so a client that does not claim it cannot use EVAL later even though
        // the server serves it.
        WireProtocol.Capability.EVAL,
        // A reload ships only the functions that changed; see WireSession.pack.
        WireProtocol.Capability.LOAD_DELTA,
    )

    /**
     * Per-compile output we need to ship to RuntimeServer: the closure in hash
     * order and its packed metadata. The functions are packed when a session
     * loads them — whole for a fresh child, or only what changed for one that
     * still holds the previous closure (see [WireSession.runOnce]).
     */
    class CompileResult(
        /** The closure's functions in hash order, as [bytes] lists them. */
        val order: List<Hash>,
        /** The closure as the CBOR list a runtime loads: element by element, [sizes] long each; let go once shipped. */
        bytes: ByteArray?,
        val sizes: IntArray,
        val metaBytes: ByteArray,
        val runDir: File,
        /**
         * Final IR packed from the store ([FinalPrograms.Packed]): each element's digest
         * as kept, and its bytes read only when shipped — a reload ships the functions
         * the child does not hold, never the whole closure.
         */
        private val kept: com.mezze.language.typechecker.compiler.FinalPrograms.Packed? = null,
    ) {
        val hashes: Set<Hash> = order.toHashSet()
        private var held: ByteArray? = bytes
        /** The whole list: as given, or read from the store when first asked (a first load). */
        val bytes: ByteArray get() = held ?: kept!!.bytes.also { held = it }
        /** Shipped: the closure lives in the child (and the store) now, not in this process. */
        fun shipped() { digests; held = ByteArray(0) }
        private val starts = IntArray(order.size).also { a -> var x = 1; for (i in order.indices) { a[i] = x; x += sizes[i] } }
        fun element(i: Int): ByteArray = kept?.takeIf { held == null }?.elements(i, i + 1) ?: bytes.copyOfRange(starts[i], starts[i] + sizes[i])
        /** Each element's SHA-256: what a reload compares with what the child holds. */
        val digests: List<ByteArray> by lazy {
            kept?.let { k -> return@lazy order.indices.map { k.digest(it) } }
            order.indices.toList().parallelStream().map { i ->
                java.security.MessageDigest.getInstance("SHA-256").apply { update(bytes, starts[i], sizes[i]) }.digest()
            }.toList()
        }
    }

    /**
     * Compile + execute once via RuntimeServer. Returns process exit code.
     * Equivalent to the `--no-watch` path of `mez dev` / `mez exec`.
     *
     * [devFlags] are pass-through CLI tokens (e.g. "--inspect",
     * "--profile", "--insight=/abs/probe.js") that the child runtime
     * applies to its Truffle Context/Engine at startup. See
     * [RuntimeServer]'s DevFlags helper for the accepted set.
     */
    fun execOnce(
        currentDir: File,
        appFile: File,
        entryName: String,
        modulePath: String,
        appName: String,
        devFlags: List<String> = emptyList(),
        appArgs: List<String> = emptyList(),
    ): Int {
        val timing = System.getenv("MEZZE_TIMING") != null
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000

        if (!appFile.exists()) {
            System.err.println("Error: App file not found: ${appFile.absolutePath}")
            return 1
        }

        initStore(currentDir)
        if (!depsFetchedOrReport(currentDir)) return 4
        val compile = compile(currentDir, appFile, entryName, appName, timing, t0) ?: return 4

        val session = WireSession.start(currentDir, timing, t0, devFlags, appName = appName) ?: return 1
        return try {
            val outcome = session.runOnce(compile, appArgs = appArgs)
            outcome.exitCode
        } finally {
            session.close()
        }
    }

    /**
     * Watch mode. Long-lived RuntimeServer; per-save: recompile, EVICT
     * changed hashes, LOAD new closure. The JVM Engine + Context stay
     * warm so Truffle's per-context caches survive (saves ~30–50 ms
     * per reload).
     *
     * Behavior:
     *
     *   - Tracks every `.mz` file the typechecker actually loaded
     *     (via ModuleResolver.snapshot) and watches their parent dirs.
     *     Re-syncs after every successful compile so newly-imported
     *     modules start being watched. Edits to deeply-imported files
     *     trigger reload, same as the entry file.
     *
     *   - Coalesces fs events (macOS fires multiple per save) and drains
     *     duplicates after compile to avoid spurious extra reloads.
     *
     *   - No keyboard shortcuts: stdin belongs entirely to the user
     *     program (see `std::effects::stdin`). Reload happens on file
     *     save; Ctrl-C stops the watch.
     */
    fun watch(
        currentDir: File,
        appFile: File,
        entryName: String,
        modulePath: String,
        appName: String,
        devFlags: List<String> = emptyList(),
    ): Int {
        val timing = System.getenv("MEZZE_TIMING") != null
        val t0 = System.nanoTime()
        persistModulePath = modulePath

        if (!appFile.exists()) {
            System.err.println("Error: App file not found: ${appFile.absolutePath}")
            return 1
        }
        initStore(currentDir)
        if (!depsFetchedOrReport(currentDir)) return 4

        // Publish a runtime session so editor tools (the sample lens, a REPL)
        // can attach to THIS warm `mez dev` runtime and EVAL against it — on the
        // project's own (devenv) toolchain, no second JVM, no duplicate GraalVM.
        // The runtime serves dev's own driver over stdio and these eval clients
        // over the socket, sharing one eval worker.
        //
        // EXACTLY ONE dev hosts the session per project, decided by a non-blocking
        // lock on `.mez/session.lock`. Without it, two `mez dev` in one project
        // would both write `.mez/session.json` (last-writer-wins, orphaning the
        // other's live port) and each delete it on exit — so one quitting would
        // wipe the survivor's session. With the lock, a second dev runs its watch
        // loop but does not publish; the OS drops the lock if the holder dies, so
        // a dev started after that can become the host. The host cleans the file
        // on exit so it never points at a dead port.
        val sessionFile = File(currentDir, ".mez/session.json")
        sessionFile.parentFile?.mkdirs()
        val sessionLockChannel = try {
            java.io.RandomAccessFile(File(currentDir, ".mez/session.lock"), "rw").channel
        } catch (_: Exception) { null }
        val sessionLock = try { sessionLockChannel?.tryLock() } catch (_: Exception) { null }
        val hostsSession = sessionLock != null
        if (!hostsSession) try { sessionLockChannel?.close() } catch (_: Exception) {}
        val devFlagsWithListen =
            if (hostsSession) devFlags + "--listen=${sessionFile.absolutePath}" else devFlags
        if (hostsSession) {
            Runtime.getRuntime().addShutdownHook(Thread { try { sessionFile.delete() } catch (_: Exception) {} })
        } else {
            System.err.println(
                "[mez] another `mez dev` is already hosting this project's sampler session; " +
                    "this one runs but won't host it.",
            )
        }

        // Created before the first session so a runtime that dies at any point —
        // even before the watch loop starts — is reported to the loop.
        val events = java.util.concurrent.LinkedBlockingQueue<DevEvent>()
        fun watchRuntime(s: WireSession) = s.onUnexpectedExit { code -> events.add(DevEvent.RuntimeStopped(s, code)) }

        var session = WireSession.start(currentDir, timing, t0, devFlagsWithListen, appName = appName) ?: return 1
        watchRuntime(session)
        var prevHashes: Set<Hash> = emptySet()

        // Ctrl-C in watch mode quits the whole session. We disable
        // native-image's own exit handlers so SigintForwarder owns SIGINT;
        // its quit hook trips this flag and interrupts THIS (watch) thread so
        // the blocking `events.take()` throws and the loop returns cleanly.
        val watchThread = Thread.currentThread()
        val quitRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        fun installQuitHook() {
            session.onQuit {
                quitRequested.set(true)
                watchThread.interrupt()
            }
            // SIGTERM quits the whole session, as Ctrl-C does. It used to be forwarded
            // to the runtime only, so `kill` on `mez dev` stopped the program and left
            // the watcher running.
            session.onTerminate {
                quitRequested.set(true)
                watchThread.interrupt()
            }
        }
        installQuitHook()

        /** Rebuild the session after wire corruption — keeps the watch
         *  loop alive across framing errors. Returns false if rebuild
         *  fails (subprocess won't start, etc); caller should bail. */
        fun restartSession(): Boolean {
            try { session.close() } catch (_: Exception) {}
            val fresh = WireSession.start(currentDir, timing, System.nanoTime(), devFlagsWithListen, appName = appName)
                ?: return false
            session = fresh
            prevHashes = emptySet()  // child has no cached state anymore
            installQuitHook()        // new session → re-arm the quit hook
            watchRuntime(fresh)
            return true
        }

        // A run can be long-lived — a server parks until Ctrl-C. If the watch
        // loop ran it inline it would block here forever and never reach the
        // file-watch loop below, so a save would never reload (the exact bug for
        // `mez dev --app server`). So each run goes on its own daemon thread, and
        // the loop stays free to notice saves. `lastRunOutcome` is what the most
        // recent run that actually FINISHED reported (null while one is parked).
        val lastRunOutcome = java.util.concurrent.atomic.AtomicReference<WireSession.RunOutcome?>(null)
        var runThread: Thread? = null
        fun launchRun(c: CompileResult, evict: Set<Hash>?) {
            // Pin the thread to the session it was launched with: a later reload
            // reassigns `session`, and this thread must keep draining the child it
            // started on (which killAndRestart then kills), never the new one.
            val s = session
            val t = Thread({
                try {
                    lastRunOutcome.set(s.runOnce(c, evict = evict))
                } catch (e: Throwable) {
                    // The session killed under us (a reload, a quit) is expected, and said nothing.
                    // Anything else is why this compile's program never ran: it is said.
                    if (!s.killed) System.err.println("${Glyphs.CROSS} the program was not run: ${e.message ?: e.javaClass.name} — save a file to try again")
                }
            }, "mez-dev-run")
            t.isDaemon = true
            runThread = t
            t.start()
        }

        // Replace the child with a fresh one, force-killing whatever it was
        // running. A parked server will not answer a graceful QUIT, so this uses
        // `kill()` rather than `close()` — otherwise reload would hang.
        fun killAndRestart(): Boolean {
            try { session.kill() } catch (_: Exception) {}
            val fresh = WireSession.start(currentDir, timing, System.nanoTime(), devFlagsWithListen, appName = appName)
                ?: return false
            session = fresh
            prevHashes = emptySet()
            installQuitHook()
            watchRuntime(fresh)
            return true
        }

        // TTY detection: colour only when stderr is an interactive terminal.
        val console = DevConsole(appName, color = System.console() != null)
        val watchedDirLabel = appFile.parentFile?.let {
            runCatching { it.toPath().let(currentDir.toPath()::relativize).toString() }.getOrNull()
        } ?: appFile.parent ?: "."

        // Project modules that do not import each other are checked at once, level by level
        // through the import graph — as `mez check` checks them. MEZZE_CHECK_THREADS=1: one at a time.
        com.mezze.language.typechecker.module.ParallelModuleChecker.threads =
            System.getenv("MEZZE_CHECK_THREADS")?.toIntOrNull() ?: Runtime.getRuntime().availableProcessors()
        val window = BatchWindow.fromEnv()
        // Every compile runs here, one at a time (the checker's state is per process): the watch
        // thread stays free to see saves while one runs, and to drop it when they make it stale.
        val compileThread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(null, r, "mez-dev-compile", 1L shl 30).apply { isDaemon = true }
        }
        val ids = SourceIds()
        var compiles = 0
        var dropped = 0
        /**
         * Compile the program from the sources as they are now: [changed] read now, every
         * other file as [ids] last recorded it — one snapshot. The compile's diagnostics are
         * kept with it, printed only if it is not dropped.
         */
        fun startCompile(changed: Set<java.nio.file.Path>): CompileJob {
            val job = CompileJob(changed, ids.snapshot(changed))
            compiles++
            val t = System.nanoTime()
            compileThread.execute {
                try {
                    invalidateChangedModules(changed, currentDir)
                    com.mezze.language.typechecker.ModuleResolver.preRead = job.sources
                    job.result = compile(currentDir, appFile, entryName, appName, timing, t,
                        diag = { job.log.appendLine(it) }, cancelled = { job.cancelled })
                } catch (_: CompileCancelled) {
                    job.cancelled = true
                } catch (e: Throwable) {
                    job.log.appendLine("${Glyphs.CROSS} the compile failed: ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    com.mezze.language.typechecker.ModuleResolver.preRead = null
                    job.secs = (System.nanoTime() - t) / 1e9
                    events.add(DevEvent.CompileDone(job))
                }
            }
            return job
        }

        try {
            // Watched BEFORE any source is read: a save between the two is an event, never lost.
            val watcher = java.nio.file.FileSystems.getDefault().newWatchService()
            val watchedDirs = HashMap<java.nio.file.Path, java.nio.file.WatchKey>()
            syncWatchedDirs(watcher, watchedDirs, appFile, currentDir)
            startFileWatcherThread(watcher, events)
            ids.rememberAll(watchedDirs.keys)

            // When the runtime was last brought back after stopping on its own: one
            // that stops again straight away is not restarted in a loop.
            var lastRuntimeRestart = 0L
            // Carries how the PREVIOUS run ended so the NEXT reload separator
            // can fold it in (`… reloaded app.mz · prev exited 0 · 0.09s`).
            var priorOutcome: DevConsole.RunResult = DevConsole.RunResult.Reloading
            // True while the current source doesn't compile — so the next good
            // save shows a `recovered` separator instead of a plain `reloaded`.
            var inErrorState = false
            var first = true
            // Saves not yet compiled: what the next compile reads afresh.
            val pending = LinkedHashSet<java.nio.file.Path>()
            var job: CompileJob? = startCompile(emptySet())

            /** Show and run what [done] compiled — a compile of the sources as they are now. */
            fun show(done: CompileJob): Int? {
                val next = done.result
                if (first) {
                    first = false
                    if (done.log.isNotEmpty()) System.err.print(done.log)
                    for (line in console.banner(watchedDirLabel, done.secs)) System.err.println(line)
                    // The first run's separator precedes its output. A first compile that fails runs nothing:
                    // it says so ("waiting for a fix"), as a later broken save does — never "running".
                    if (next != null) {
                        System.err.println(console.separator("running · ^C to stop"))
                        System.err.println(console.blank())
                        launchRun(next, null)
                        prevHashes = next.hashes
                    } else {
                        System.err.println(console.blank())
                        System.err.println(console.errorSeparator(appFile.name))
                        inErrorState = true
                    }
                    return null
                }
                val changed = done.changed.map { it.fileName.toString() }.sorted().let { names ->
                    when (names.size) { 0 -> appFile.name; 1 -> names[0]; else -> "${names[0]} +${names.size - 1}" }
                }
                // Clear the visible screen on EVERY reload (success OR
                // error) so each save shows only the fresh result;
                // scrollback keeps the old output. No-op off a TTY.
                System.err.print(console.clearScreen())
                if (done.log.isNotEmpty()) System.err.print(done.log)
                if (next == null) {
                    // Save doesn't compile: the diagnostic is printed; add a persistent
                    // "waiting for a fix" marker and keep the prior run alive underneath.
                    System.err.println(console.blank())
                    System.err.println(console.errorSeparator(changed))
                    inErrorState = true
                    return null
                }
                // Separator PRECEDES this run's output. Coming out of
                // an error → `recovered`; otherwise a normal reload
                // that folds in how the previous run ended.
                System.err.println(console.blank())
                if (inErrorState) {
                    System.err.println(console.recovered(changed, done.secs))
                } else {
                    System.err.println(console.separator(
                        label = "reloaded $changed · ${fmtSecs(done.secs)}",
                        priorStatus = console.priorStatus(priorOutcome),
                    ))
                }
                inErrorState = false
                System.err.println(console.blank())

                // Is the previous run still going? A parked server
                // is — and it holds its socket — so it must be
                // force-killed and replaced with a fresh child
                // before the recompiled code can bind. A run that
                // already returned (the tour) keeps its child and
                // hot-reloads with EVICT, which is faster.
                val stillRunning = runThread?.isAlive == true
                if (stillRunning) {
                    priorOutcome = DevConsole.RunResult.Reloading
                    if (!killAndRestart()) {
                        System.err.println(console.separator("couldn't restart runtime — exiting"))
                        return 1
                    }
                    launchRun(next, null)  // fresh child: no cached state to EVICT
                } else {
                    // EVICT: hashes that were in the previous closure
                    // but aren't in the new one — functions whose
                    // source changed. New hashes were never cached.
                    val evict = prevHashes - next.hashes
                    val ended = lastRunOutcome.get()
                    priorOutcome = when (ended?.reason) {
                        null -> DevConsole.RunResult.Reloading
                        "wire_error", "crashed" -> DevConsole.RunResult.Crashed
                        else -> DevConsole.RunResult.Exited(ended.exitCode)
                    }
                    // A dead/corrupt child can't be hot-reloaded —
                    // bring up a fresh one first.
                    if (ended?.reason == "wire_error" || ended?.reason == "crashed") {
                        if (!killAndRestart()) {
                            System.err.println(console.separator("couldn't restart runtime — exiting"))
                            return 1
                        }
                        launchRun(next, null)
                    } else {
                        launchRun(next, if (evict.isEmpty()) null else evict)
                    }
                }
                prevHashes = next.hashes
                return null
            }

            while (!quitRequested.get()) {
                // With no compile running, saves waiting are compiled once the batch window says so.
                val due = if (job == null) window.dueIn(System.nanoTime()) else Long.MAX_VALUE
                val event = try {
                    when {
                        due == Long.MAX_VALUE -> events.take()
                        due <= 0 -> null
                        else -> events.poll(due, java.util.concurrent.TimeUnit.NANOSECONDS)
                    }
                } catch (_: InterruptedException) {
                    // Ctrl-C quit hook interrupted us — leave the loop, the
                    // finally-block closes the child.
                    break
                }
                when (event) {
                    null -> {
                        // The batch is due: every save since the last compile began, compiled once.
                        window.taken()
                        if (job == null && pending.isNotEmpty()) {
                            if (timing) System.err.println("[dev] batch of ${pending.size} changed file(s)")
                            job = startCompile(LinkedHashSet(pending))
                            pending.clear()
                        }
                    }
                    is DevEvent.FilesChanged -> {
                        // A duplicate event of a save already compiled (or being compiled), or a
                        // file back to what that compile read, changes nothing.
                        val real = event.files.filter { it in pending || ids.changedSince(it) }
                        if (real.isEmpty()) continue
                        pending += real
                        window.saw(System.nanoTime())
                        // The compile running read these files as they were: what it makes would never
                        // run. Dropped now — at its next checkpoint — and these join the next batch.
                        job?.cancelled = true
                    }
                    is DevEvent.CompileDone -> {
                        val done = event.job
                        if (done !== job) continue
                        job = null
                        if (done.cancelled || pending.isNotEmpty()) {
                            // Saved since it read its sources: never shown, never run. The next batch
                            // (already waiting) compiles the sources as they are now.
                            dropped++
                            if (timing) System.err.println("[dev] dropped a stale compile (${pending.size} file(s) saved since); compiles=$compiles dropped=$dropped")
                            continue
                        }
                        show(done)?.let { return it }
                        syncWatchedDirs(watcher, watchedDirs, appFile, currentDir)
                        ids.rememberAll(watchedDirs.keys)
                        // Idle until the next save, and holding only ids: what the compile made is garbage now.
                        // Collected here, while nothing waits on it, rather than promoted and kept until a
                        // collection mid-compile — the heap (and the process) otherwise grew with every reload.
                        if (events.isEmpty() && pending.isEmpty()) collectIdle(timing)
                    }
                    is DevEvent.RuntimeStopped -> {
                        // Already replaced (a reload killed it, or an older report).
                        if (event.session !== session) continue
                        val now = System.nanoTime()
                        if (lastRuntimeRestart != 0L && now - lastRuntimeRestart < 10_000_000_000L) {
                            // It stopped again right after a restart: say so, and stop
                            // advertising a session nothing answers, so the editor falls
                            // back to a runtime of its own. A save tries again.
                            System.err.println(console.separator("runtime stopped again (exit ${event.exitCode}) — save a file to retry"))
                            if (hostsSession) try { sessionFile.delete() } catch (_: Exception) {}
                            continue
                        }
                        lastRuntimeRestart = now
                        if (!restartSession()) {
                            System.err.println(console.separator("runtime stopped (exit ${event.exitCode}) and couldn't restart — exiting"))
                            return 1
                        }
                        System.err.println(console.separator("runtime stopped (exit ${event.exitCode}) — restarted; save a file to run again"))
                    }
                }
            }
            // Left the loop → Ctrl-C quit. 130 is the conventional
            // "terminated by SIGINT" exit code.
            return 130
        } finally {
            compileThread.shutdownNow()
            // Force-kill rather than close(): a run is still on its background
            // thread draining the child, and close() would drain the SAME stream
            // concurrently — interleaved reads corrupt frame boundaries (seen as
            // a bogus "unexpected frame: CLOSE_SESSION" on Ctrl-C). kill() does
            // not read the wire; the run thread just takes EOF and ends quietly.
            // The child already got SIGINT (forwarded) and is shutting down.
            session.kill()
        }
    }

    /**
     * What a child holding [held] needs to run [closure]: every function it does not
     * hold exactly — new, or under a hash it holds with different IR — and the hashes
     * (hex) it holds that [closure] no longer has. [byHash] is [closure] by hash.
     */
    internal fun closureDelta(
        order: List<Hash>,
        digests: List<ByteArray>,
        held: Map<Hash, ByteArray>,
    ): Pair<List<Int>, List<String>> {
        val changed = order.indices.filter { i -> val h = held[order[i]]; h == null || !h.contentEquals(digests[i]) }
        val present = order.toHashSet()
        val drop = held.keys.filter { it !in present }.map { it.hex }
        return changed to drop
    }

    private fun fmtSecs(s: Double): String =
        if (s < 1.0) "${(s * 1000).toInt()}ms" else "${"%.2f".format(s)}s"

    // ─── Watch helpers: file watcher, dep tracking ──────────

    private sealed class DevEvent {
        /** Sources saved: absolute, normalized paths. */
        data class FilesChanged(val files: Set<java.nio.file.Path>) : DevEvent()
        /** [session]'s runtime ended on its own with [exitCode]. */
        data class RuntimeStopped(val session: WireSession, val exitCode: Int) : DevEvent()
        /** [job] ended: compiled, failed, or dropped at a checkpoint. */
        class CompileDone(val job: CompileJob) : DevEvent()
    }

    /** A save came that a running compile's snapshot does not have: the compile stops at its next checkpoint. */
    internal class CompileCancelled : RuntimeException(null, null, false, false)

    /** One compile of one snapshot of the sources: [changed] read for it, every other file as last recorded. */
    private class CompileJob(val changed: Set<java.nio.file.Path>, val sources: Map<String, com.mezze.language.typechecker.KnownSource>) {
        /** Set by the watch thread when a save makes this compile stale. */
        @Volatile var cancelled = false
        /** Its diagnostics, printed only if it is shown. */
        val log = StringBuilder()
        @Volatile var result: CompileResult? = null
        @Volatile var secs = 0.0
    }

    /** A full collection while `mez dev` waits for a save: a compile's garbage, gone before the next compile. */
    private fun collectIdle(timing: Boolean) {
        val t = System.nanoTime()
        System.gc()
        if (timing) System.err.println("[dev] idle collection ${(System.nanoTime() - t) / 1_000_000}ms")
    }

    /**
     * Tell the typechecker that these source files changed, so the next
     * compile re-reads them instead of returning the cached typed-module.
     * Only invalidates modules under the project root — stdlib never changes
     * during a dev session.
     */
    private fun invalidateChangedModules(changedFiles: Set<java.nio.file.Path>, projectRoot: File) {
        if (changedFiles.isEmpty()) return
        val rootPath = projectRoot.toPath().toAbsolutePath().normalize()
        val toEvict = mutableSetOf<String>()
        for ((modulePath, module) in com.mezze.language.typechecker.ModuleResolver.projectModuleFiles()) {
            val filePath = module.first.takeIf { it.isNotBlank() } ?: continue
            val abs = java.nio.file.Paths.get(filePath).toAbsolutePath().normalize()
            if (!abs.startsWith(rootPath)) continue
            if (abs in changedFiles) toEvict.add(modulePath)
        }
        if (toEvict.isNotEmpty()) {
            com.mezze.language.typechecker.ModuleResolver.invalidateModulePaths(toEvict)
            com.mezze.language.typechecker.module.ModuleTypeChecker.invalidateModulePaths(toEvict)
        }
    }

    /**
     * Watch every dir that contains a `.mz` file the typechecker
     * actually loaded for this project. After each compile we recompute
     * the set — newly-imported modules' dirs get added, no-longer-
     * imported ones get unregistered.
     */
    private fun syncWatchedDirs(
        watcher: java.nio.file.WatchService,
        watchedDirs: MutableMap<java.nio.file.Path, java.nio.file.WatchKey>,
        sourceFile: File,
        projectRoot: File,
    ) {
        val rootPath = projectRoot.toPath().toAbsolutePath().normalize()
        val wanted = HashSet<java.nio.file.Path>()
        // Always include the entry file's parent.
        wanted.add(sourceFile.parentFile.toPath().toAbsolutePath().normalize())
        // Files only: no module's tree is read for this (snapshot() read every one, every reload).
        for ((_, module) in com.mezze.language.typechecker.ModuleResolver.projectModuleFiles()) {
            val filePath = module.first.takeIf { it.isNotBlank() } ?: continue
            val abs = java.nio.file.Paths.get(filePath).toAbsolutePath().normalize()
            if (abs.startsWith(rootPath)) {
                wanted.add(abs.parent ?: continue)
            }
        }
        for (dir in wanted) {
            if (dir !in watchedDirs && java.nio.file.Files.isDirectory(dir)) {
                watchedDirs[dir] = dir.register(
                    watcher,
                    java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY,
                    java.nio.file.StandardWatchEventKinds.ENTRY_CREATE,
                    java.nio.file.StandardWatchEventKinds.ENTRY_DELETE,
                )
            }
        }
        val iter = watchedDirs.entries.iterator()
        while (iter.hasNext()) {
            val (dir, key) = iter.next()
            if (dir !in wanted) { key.cancel(); iter.remove() }
        }
    }

    private fun startFileWatcherThread(
        watcher: java.nio.file.WatchService,
        events: java.util.concurrent.BlockingQueue<DevEvent>,
    ) {
        Thread {
            while (true) {
                val key = try { watcher.take() } catch (_: InterruptedException) { return@Thread } catch (_: java.nio.file.ClosedWatchServiceException) { return@Thread }
                // The watched directory: resolving the full path is what lets a write
                // this process made be recognised by CONTENT and dropped.
                val dir = key.watchable() as? java.nio.file.Path
                val files = mutableSetOf<java.nio.file.Path>()
                for (event in key.pollEvents()) {
                    val filename = event.context()?.toString() ?: continue
                    if (!filename.endsWith(".mz") || dir == null) continue
                    val changed = dir.resolve(filename).toAbsolutePath().normalize()
                    if (SelfWrites.wasSelfWritten(changed.toFile())) {
                        // Our own write, byte for byte. A real edit changes the hash
                        // and passes through, so this can never swallow a change.
                        continue
                    }
                    files.add(changed)
                }
                key.reset()
                if (files.isNotEmpty()) events.add(DevEvent.FilesChanged(files))
            }
        }.apply { isDaemon = true; name = "mez-watch-fs" }.start()
    }

    /**
     * Pre-flight: a run needs its declared JVM deps fetched, and those jars are
     * a RUNTIME requirement a compile can't supply. Check BEFORE compiling (and
     * before spawning the runtime) so a missing dep stops the dev flow at once
     * with an actionable `mez sync` message, instead of after a wasted compile —
     * and on every watch reload. Returns false (message printed) when deps are
     * missing; the caller aborts. `mez check` deliberately does NOT gate on this
     * — typechecking needs the package interfaces, not the runtime jars.
     */
    private fun depsFetchedOrReport(currentDir: File): Boolean {
        val msg = com.mezze.language.cli.`package`.ResolvedJarsClasspath.collect(currentDir).missingSyncMessage()
            ?: return true
        System.err.println("${Glyphs.CROSS} $msg")
        return false
    }

    /** Set up the project store + typechecker singletons. */
    private fun initStore(currentDir: File) {
        System.setProperty("mezze.project.root", currentDir.absolutePath)
        // Opens + invalidates cache written by a different mez version, so
        // `mez exec` / `mez dev` never run stale IR after a toolchain switch
        // (see ProjectStore). Covers both — they route through here.
        val store = ProjectStore.open(currentDir)
        com.mezze.language.typechecker.PrecompiledStdlib.setStore(store)
        com.mezze.language.typechecker.ModuleResolver.setStore(store)
        // Incremental typecheck reuse: a project module unchanged since the last
        // run is read back from the store, not re-checked (same CheckedModuleCache
        // `mez check` uses — off until a command sets cacheStore). Flush its async
        // writers + close the store at exit, mirroring CheckCommand. CLI-only: the
        // WASM runtime never runs this path, so it never opens SQLite.
        com.mezze.language.typechecker.ModuleResolver.cacheStore = lazyOf(store)
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { com.mezze.language.typechecker.compiler.FinalPrograms.awaitKept() }
            com.mezze.language.typechecker.module.CheckedModuleCache.flush()
            try { store.close() } catch (_: Exception) {}
        })
        projectStore = store
    }

    /** The app's module in the store, when compiles are written to it as a build's are ([persist]); set by [watch]. */
    private var persistModulePath: String? = null

    /** The last compile's store write, still running; the next compile's waits for it. Holds nothing once done. */
    private var persisting: java.util.concurrent.CompletableFuture<Void>? = null

    /**
     * What `mez build` writes after compiling — the program's IR, edges and code
     * hashes, its index rows, the app's function list — written for a `mez dev`
     * compile too, on a thread of its own: IR goes into the store as it is
     * produced, and a build after a dev session finds it there. Only the functions
     * the store does not hold yet are made (on an edit, the few the edit reached),
     * here, before the compile's final IR is let go.
     */
    private fun persist(result: com.mezze.language.typechecker.TypeCheckResult, appFile: File, source: String, ast: com.mezze.language.parsedast.ParsedModule, appName: String, entryName: String, entryHash: com.mezze.language.typedast.Hash) {
        val modulePath = persistModulePath ?: return
        val store = projectStore ?: return
        persisting?.join()
        val stored = store.getAppFunctionHashes(appName).toHashSet()
        val all = result.loweredFunctions
        val hashes = all.functionHashes()
        val made = HashMap<Int, FunctionIR>()
        for (i in hashes.indices) if (hashes[i] !in stored) made[i] = all[i]
        val lowered = com.mezze.language.truffleir.LazyFunctionList(hashes, { i -> made[i]?.name ?: "" }) { i -> made[i] ?: error("the store write asked for a function it holds") }
        val toWrite = result.copy(loweredFunctions = lowered)
        val sourceHash = java.security.MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }
        persisting = java.util.concurrent.CompletableFuture.runAsync({
            try {
                val parsedOf = object : AbstractMap<String, com.mezze.language.parsedast.ParsedModule>() {
                    override val entries by lazy { com.mezze.language.typechecker.ModuleResolver.getAllParsedModules().entries }
                    override fun get(key: String) = com.mezze.language.typechecker.ModuleResolver.parsedModuleOf(key)
                    override fun containsKey(key: String) = get(key) != null
                }
                com.mezze.language.typechecker.PhaseTiming.phase(null, "dev-persist") {
                    com.mezze.language.codebase.StorePopulator.populate(store, toWrite, modulePath, appFile.absolutePath, sourceHash,
                        entrySource = source, parsedModule = ast, loadedParsedModules = parsedOf, stored = stored, keepIR = false, app = appName) {
                        store.putApp(appName, entryHash, entryName, modulePath, appFile.absolutePath)
                        store.setAppPerformerRecords(appName, result.performerRecords)
                    }
                }
            } catch (e: Exception) {
                // The index is for the next build and the editor; this compile's program is shipped already.
                System.err.println("warning: the project store was not updated: ${e.message}")
            }
        }) { r -> Thread(r, "mez-dev-persist").apply { isDaemon = false; start() } }
    }

    /** `MEZZE_DEV_TEST_HOLD_MS`: how long a compile waits after checking, so a test can save a file while it runs. */
    private val holdForTest: Long? = System.getenv("MEZZE_DEV_TEST_HOLD_MS")?.toLongOrNull()

    /** The project store [initStore] opened; what `std::codebase` questions are answered from. */
    private var projectStore: com.mezze.language.store.MezzeStore? = null

    /**
     * Parse + typecheck + lower the user app. Writes CBOR files under
     * `.mez/run/` (overwriting per run). Returns null on failure.
     */
    private fun compile(
        currentDir: File,
        appFile: File,
        entryName: String,
        appName: String,
        timing: Boolean,
        t0: Long,
        diag: (String) -> Unit = System.err::println,
        cancelled: () -> Boolean = { false },
    ): CompileResult? = try {
        compileNow(currentDir, appFile, entryName, appName, timing, t0, diag, cancelled)
    } finally {
        // Between compiles the modules' bodies are the store's, not this process's: the next compile reads them back.
        // Waiting for them to be kept rethrows a put the store refused. That loses what was kept, not the
        // program compiled: said, and the compile stands. (Thrown from here it replaced the compile's result,
        // and a program that had compiled was shown as a failed compile and never run.)
        try {
            com.mezze.language.typechecker.module.CheckedModuleCache.releaseKept()
        } catch (e: Exception) {
            val why = (if (e is java.util.concurrent.ExecutionException) e.cause else e) ?: e
            System.err.println("warning: the project store was not updated: ${why.message ?: why.javaClass.name}")
        }
        com.mezze.language.typechecker.module.ModuleTypeChecker.forgetBodies()
    }

    private fun compileNow(
        currentDir: File,
        appFile: File,
        entryName: String,
        appName: String,
        timing: Boolean,
        t0: Long,
        diag: (String) -> Unit,
        cancelled: () -> Boolean,
    ): CompileResult? {
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        /** A save came that this compile's sources do not have: what it makes would never run. */
        fun checkpoint() { if (cancelled()) throw CompileCancelled() }

        // The entry's text as this compile's snapshot holds it, when there is one.
        val source = com.mezze.language.typechecker.ModuleResolver.preRead
            ?.get(appFile.toPath().toAbsolutePath().normalize().toString())?.text ?: appFile.readText()
        val parser = MezzeParser()
        // Named relative to the project (SourcePaths), as the modules it imports are.
        val parseResult = parser.parseWithRecovery(source, file = com.mezze.language.parsedast.SourcePaths.name(appFile.toPath(), currentDir.toPath()))
        if (parseResult.errors.isNotEmpty()) {
            diag(ParseErrorFormatter.formatAll(parseResult.errors))
            return null
        }
        val ast = parseResult.module
        if (timing) System.err.println("[${ms()}ms] parsed")
        checkpoint()

        // #46: load precompiled dependency IR so the typechecker serves it
        // instead of re-lowering deps. No-op when no dep has a compiled store.
        DepStoreLoader.load(currentDir)

        val typeChecker = TypeChecker(strictTopLevel = true)
        // `mez dev` enters the program exactly where `mez build` does — the declared
        // entry — so it lowers under the same roots, and a build after it reuses its IR.
        com.mezze.language.typechecker.compiler.LoweringFlags.closedWorldRoots = entryName
        com.mezze.language.typechecker.compiler.FinalPrograms.wanted = true
        com.mezze.language.typechecker.compiler.FinalPrograms.last = null
        val rawResult = try {
            com.mezze.language.typechecker.PhaseTiming.phase(null, "dev-check") { typeChecker.checkParsedModule(ast, currentDir.toPath(), enablePrelude = true) }
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            diag(com.mezze.language.langservice.printing.ErrorFormatter.format(e, source))
            return null
        } catch (e: com.mezze.language.typechecker.module.ModuleError) {
            // An error in an IMPORTED module (e.g. a parse error in a `use`d file)
            // surfaces as a ModuleError. Render it with the SAME structured
            // diagnostic `mez check` uses (error[M08xx] + caret + hint) instead of
            // letting it escape to the top-level `✗ … re-run with --verbose`
            // boundary, which reads as a raw one-liner in the dev console.
            diag(com.mezze.language.langservice.printing.ErrorFormatter.formatModuleError(e))
            return null
        } catch (e: com.mezze.language.typechecker.ModuleError) {
            // The resolver's own ModuleError (an import cycle, an ambiguous path)
            // escapes before the loader converts it. Rendered as `mez check` renders
            // it; left uncaught it ended the whole watch loop on one bad save.
            val converted = com.mezze.language.typechecker.module.ModuleLoader.toModuleError(e)
            diag(com.mezze.language.langservice.printing.ErrorFormatter.formatModuleError(converted))
            return null
        }
        if (rawResult is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Failure) {
            diag(TypeCheckRunner.formatErrors(rawResult, source))
            return null
        }
        checkpoint()
        val result = com.mezze.language.typechecker.PhaseTiming.phase(null, "dev-wrap") { TypeCheckRunner.wrapSuccess(
            rawResult as com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Success
        ) }
        if (timing) System.err.println("[${ms()}ms] typechecked + lowered (${result.loweredFunctions.size} fns)")

        val decls = result.typedModule?.decls?.filterIsInstance<TypedLetDecl>().orEmpty()
        EntryPointCheck.entryDiagnostic(decls, entryName, result.metadataByHash, result.allEffects, result.performerEffects,
            parsed = ast, projectRoot = currentDir)?.let { d ->
            diag(d.render(source))
            return null
        }
        val entry = decls.first { it.name == entryName }

        // Entry identity = content hash (== entry FunctionIR.hash). Resolved
        // once here at the front door from the user-named entry; carried as a
        // hash through packing / runtime selection. entryName kept as display.
        val entryHash = entry.hash
        // Fold `comptime` HERE, in the process that holds the store, as `mez build`
        // does. Left to the runtime child, a block that asks `std::codebase` a
        // question had no codebase to ask: the runtime never opens the store.
        val codebase = projectStore?.let { store ->
            com.mezze.language.codebase.CodebaseHostAdapter(
                com.mezze.language.codebase.CodebaseQueries(store),
                prepare = { ProjectIndex.ensure(store, currentDir) },
            )
        }
        val T = com.mezze.language.typechecker.PhaseTiming
        var reachList: List<FunctionIR>? = null
        val metaBytes = NativeBuildPath.packEmbeddedAppMeta(
            appName = appName,
            entryHash = entryHash.hex,
            entryName = entryName,
            performerRecords = result.performerRecords,
        )
        val runDir = com.mezze.language.store.ProjectLayout.runDir(currentDir).apply { mkdirs() }
        // Final IR kept by the last compile of this app (dev's or build's): only what the
        // edit reached is computed, and the rest is spliced in from the store, never decoded.
        // A test holds the compile here, to save a file while it runs (DevWatchTest).
        holdForTest?.let { ms -> val end = System.nanoTime() + ms * 1_000_000; while (System.nanoTime() < end && !cancelled()) Thread.sleep(5) }
        checkpoint()
        // The store write starts here, before packing. Tried: starting it after the runtime's shipment (its
        // transaction holds the store ~0.5 s at 100 modules while packing reads it) raced the final IR's
        // release ("final IR was let go"), and DevWatchTest then saw a reload run a stale module.
        persist(result, appFile, source, ast, appName, entryName, entryHash)
        val finalSession = com.mezze.language.typechecker.compiler.FinalPrograms.last
        val reused = finalSession?.packed(result.performerRecords) { _ -> emptyList<Array<String>>() to emptyList() }
        if (timing && finalSession != null) System.err.println("[final] reused=${reused != null} computed=${finalSession.dirty?.size} full=${finalSession.fullBecause}")
        if (reused != null) {
            finalSession.keepLater()
            return CompileResult(reused.order, null, reused.sizes, metaBytes, runDir, kept = reused)
        }
        val rawClosure: List<FunctionIR> = try {
            val reach = T.phase(null, "dev-closure") { NativeBuildPath.computeReachableClosure(result.loweredFunctions) }
            reachList = reach
            T.phase(null, "dev-comptime") { ComptimeHost.reduce(reach, result.performerRecords, codebase) }
        } catch (e: com.mezze.language.comptime.ComptimeReduction.ComptimeFailure) {
            diag(e.message ?: "comptime failed")
            return null
        }
        // #446 — canonicalize iter/seq/list HOF chains into FusedChainIR.
        // StdlibPrecompiler runs this on stdlib functions at build time;
        // we need to run it again on user code (and any reachable stdlib
        // functions whose callers compose chains) so map+fold chains etc.
        // in user code get fused.
        val closureMap = rawClosure.associateBy { it.hash }
        val canonicalized = T.phase(null, "dev-canon") { com.mezze.language.truffleir.ChainCanonicalizer.canonicalize(closureMap) }
        // In hash order, as the closure walk returns it: the order a delta LOAD's
        // receiver rebuilds, so a closure sent in parts is the closure sent whole.
        val closure = rawClosure.map { canonicalized[it.hash] ?: it }.sortedBy { it.hash.hex }
        val elements = T.phase(null, "dev-pack") { closure.parallelStream().map { com.mezze.language.store.StoreSerialization.serializeFunctionIRElement(it) }.toList() }
        finalSession?.let { s ->
            s.packedFully(closure, elements, hadComptime = rawClosure !== reachList)
            s.keepLater()
        }
        return CompileResult(closure.map { it.hash }, com.mezze.language.store.StoreSerialization.joinFunctionIRList(elements), elements.map { it.size }.toIntArray(), metaBytes, runDir)
    }

}

/**
 * One open wire-protocol session with a RuntimeServer subprocess. Tracks
 * Ctrl-C wiring and the I/O streams; per-run reporting goes through
 * [runOnce] which sends EVICT/LOAD and consumes frames until EXITED.
 */
internal class WireSession private constructor(
    private val process: Process,
    private val toChild: OutputStream,
    private val fromChild: InputStream,
    private val shutdownHook: Thread,
    private val timing: Boolean,
) {

    private val signalHandler = SigintForwarder(toChild, process)
    private val winchForwarder = WinchForwarder(toChild)
    private val sigtermForwarder = SigtermForwarder(toChild, process)
    private val rawModeManager = RawModeManager()

    /**
     * Set to the child's exit code when the RuntimeServer process dies.
     * Initialized via process.onExit() in init{}; consulted by
     * drainUntilExited so we can report crash promptly instead of waiting
     * on a blocking read that won't terminate until the OS finishes
     * closing the pipe. -1 means "not dead yet".
     */
    @Volatile private var childExitCode: Int = -1
    /** Set by [kill] so a drain hitting EOF from the forced teardown reports a
     *  quiet end instead of "the runtime exited unexpectedly". */
    @Volatile private var killing: Boolean = false

    /**
     * Captured tail of the child's real stderr (fd 2). Normal user stderr rides
     * the wire as STDERR_DATA frames; fd 2 only carries the pre-wire fatal path
     * — a RuntimeServer startup crash, or a Truffle/libgraal init failure — which
     * used to dump a raw JVM stack trace straight to the terminal via
     * redirectError(INHERIT). We PIPE it and drain it here instead, so on a
     * crash we can show a graceful message by default and the raw trace only
     * under --verbose. Bounded so a runaway child can't exhaust memory.
     */
    private var childStderr: StderrTail? = null

    /** Keep the drain [start] attached to the child's piped stderr. */
    private fun captureStderr(tail: StderrTail) { childStderr = tail }

    private fun reportChildStderr() { childStderr?.report() }

    /**
     * The tail of a child's piped stderr, drained on a daemon thread from the
     * moment the child starts — before there is a session, so a child that dies
     * before it connects still says why.
     */
    internal class StderrTail(errStream: InputStream) {
        private val text = StringBuilder()
        private val lock = Any()

        init {
            thread(isDaemon = true, name = "mez-child-stderr") {
                try {
                    errStream.bufferedReader().forEachLine { line ->
                        synchronized(lock) {
                            if (text.length < 64 * 1024) text.append(line).append('\n')
                        }
                    }
                } catch (_: Exception) { /* stream closed on child exit — done */ }
            }
        }

        /** The captured tail, trimmed; empty if the child said nothing on fd 2. */
        fun text(): String = synchronized(lock) { text.toString().trim() }

        /**
         * Print the reason a child crash occurred, honouring --verbose: the raw
         * captured stderr (usually a JVM/Truffle trace) only when verbose, otherwise
         * a one-line pointer. Keeps a hard child crash from ever dumping a trace by
         * default while still making it one flag away.
         */
        fun report() {
            val captured = text()
            if (captured.isEmpty()) return
            if (com.mezze.language.cli.CliContext.verbose) {
                System.err.println(captured)
            } else {
                System.err.println("    (re-run with --verbose for the underlying error)")
            }
        }
    }

    /**
     * Parent-side mirror of the runId the child will assign to the next
     * (or current) run. Used to tag STDIN_DATA frames so the child can
     * drop bytes intended for a prior run after a `mez dev` reload (#243
     * Race C: forwarder ships bytes between the parent's LOAD send and
     * the child's per-run reset; without runId tagging those bytes
     * silently land in the wrong run's buffer or get reset away).
     *
     * Incremented at the top of runOnce; the forwarder reads the current
     * value when shipping each chunk.
     */
    private val currentRunId = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Stdin forwarder: lazily spawned when the child first asks for stdin
     * via STDIN_REQUEST. Reads from parent's System.in, ships STDIN_DATA
     * frames to the child, sends STDIN_EOF on EOF. Stays alive for the
     * rest of the session; subsequent STDIN_REQUEST frames are no-ops
     * because the reader is already pulling.
     */
    @Volatile private var stdinForwarder: Thread? = null
    private val stdinForwarderLock = Any()

    init {
        signalHandler.install()
        winchForwarder.install()
        sigtermForwarder.install()
        // SIGTERM to `mez` stops the runtime on purpose: not an exit to recover from.
        sigtermForwarder.onTerm = { closing = true; terminateHook?.invoke() }
        // When the child exits (for any reason), record its exit code
        // and close fromChild so any blocked WireFrameCodec.read returns
        // promptly. Without this, a SIGKILL or OOM on the child can leave
        // the parent hanging until the kernel decides to close the pipe,
        // which on some systems takes seconds.
        process.onExit().thenAccept { p ->
            childExitCode = p.exitValue()
            try { fromChild.close() } catch (_: Exception) {}
            if (!killing && !closing) unexpectedExitHook?.invoke(p.exitValue())
        }
    }

    /** Set by [close], as [killing] is by [kill]: the exit that follows is asked for. */
    @Volatile private var closing: Boolean = false
    @Volatile private var unexpectedExitHook: ((Int) -> Unit)? = null
    @Volatile private var terminateHook: (() -> Unit)? = null

    /** Run [hook] when `mez` itself is sent SIGTERM (after the runtime is told). */
    fun onTerminate(hook: () -> Unit) { terminateHook = hook }

    /**
     * Run [hook] with the exit code if the runtime process ends WITHOUT being asked
     * to (not [close], not [kill]): a crash, an OOM kill, a signal from outside.
     * `mez dev` uses it to bring the runtime back, so the session it publishes for
     * the editor never points at a dead port.
     */
    fun onUnexpectedExit(hook: (Int) -> Unit) {
        unexpectedExitHook = hook
        if (childExitCode != -1 && !killing && !closing) hook(childExitCode)
    }

    /** Result of one LOAD cycle. */
    data class RunOutcome(val exitCode: Int, val reason: String)

    /**
     * Install a watch-mode quit hook: the next Ctrl-C interrupts the running
     * program AND runs [hook] so the watch loop can unblock and return. Only
     * `mez dev` watch mode calls this; `--no-watch` leaves it unset so a
     * Ctrl-C there just ends the single run.
     */
    fun onQuit(hook: () -> Unit) = signalHandler.setQuitHook(hook)

    /**
     * Send (optional) EVICT + LOAD, stream output, return when EXITED
     * arrives. The session stays open for the next run.
     */
    fun runOnce(
        compile: WireRunner.CompileResult,
        evict: Set<Hash>? = null,
        appArgs: List<String> = emptyList(),
    ): RunOutcome {
        // Bump our parent-side runId mirror BEFORE sending LOAD, so any
        // STDIN_DATA the forwarder ships from now on is tagged for the
        // new run. Bytes the forwarder shipped before this point still
        // carry the prior runId and the child can correctly drop them
        // as stale.
        currentRunId.incrementAndGet()
        if (evict != null && evict.isNotEmpty()) {
            send(WireFrame.of(MessageType.EVICT, Evict(hashes = evict.map { it.hex })))
        }
        val shipment = pack(compile)
        // Ship per-run process surface so the child's process_args / env
        // / cwd reflect what the user passed to mez, not the JVM launcher.
        val env: Map<String, String>? = try { System.getenv() } catch (_: Exception) { null }
        val cwd: String? = try { File("").absoluteFile.path } catch (_: Exception) { null }
        send(WireFrame.of(MessageType.LOAD, Load(
            fnsCborPath = shipment.fnsFile.absolutePath,
            metaCborPath = shipment.metaFile.absolutePath,
            mode = "run",
            argv = appArgs,
            cwd = cwd,
            env = env,
            deltaOf = shipment.deltaOf,
            drop = shipment.drop,
        )))
        return when (val drained = drain()) {
            is Drained.Run -> drained.outcome
            is Drained.Eval -> {
                // An EVAL_RESULT during a LOAD run means the two flows are
                // interleaved on one session, which this client never does.
                System.err.println("Protocol error: EVAL_RESULT arrived during a run")
                RunOutcome(exitCode = 1, reason = "protocol_error")
            }
        }
    }

    /** What the HELLO/WELCOME handshake agreed; set once by [start]. */
    internal var agreedCapabilities: List<String> = emptyList()

    /**
     * The closure the child has loaded — confirmed by its LOADED — and that
     * LOAD's run id. A later LOAD ships only the functions that differ from it.
     * Null until a LOAD is confirmed; a fresh child holds nothing.
     */
    @Volatile private var loadedClosure: Pair<Long, Map<Hash, ByteArray>>? = null
    /** The closure of the LOAD in flight (each function's digest), confirmed into [loadedClosure] by its LOADED. */
    @Volatile private var pendingClosure: Map<Hash, ByteArray>? = null

    private class Shipment(val fnsFile: File, val metaFile: File, val deltaOf: Long?, val drop: List<String>)

    /**
     * Write [compile]'s closure for the child: whole, or — when the child holds an
     * earlier closure and speaks [WireProtocol.Capability.LOAD_DELTA] — only the
     * functions it does not hold exactly, plus the hashes it must drop. A function
     * whose hash is unchanged but whose IR is not equal is shipped again, so the
     * child's closure is always the one this compile produced.
     */
    private fun pack(compile: WireRunner.CompileResult): Shipment {
        val order = compile.order
        val base = loadedClosure?.takeIf { WireProtocol.Capability.LOAD_DELTA in agreedCapabilities }
        loadedClosure = null
        // Digests, not IR: what the child holds is remembered as 32 bytes a function.
        pendingClosure = HashMap<Hash, ByteArray>(order.size * 2).also { m -> for (i in order.indices) m[order[i]] = compile.digests[i] }
        val (fns, deltaOf, drop) = com.mezze.language.typechecker.PhaseTiming.phase(null, "dev-delta") {
            if (base == null) Triple(null, null, emptyList())
            else WireRunner.closureDelta(order, compile.digests, base.second).let { (changed, drop) -> Triple(changed, base.first, drop) }
        }
        val fnBytes = com.mezze.language.typechecker.PhaseTiming.phase(null, "dev-ship") {
            if (fns == null) compile.bytes else com.mezze.language.store.StoreSerialization.joinFunctionIRList(fns.map { compile.element(it) })
        }
        val fnsFile = File(compile.runDir, "fns.cbor").apply { writeBytes(fnBytes) }
        compile.shipped()
        val metaFile = File(compile.runDir, "meta.cbor").apply { writeBytes(compile.metaBytes) }
        if (timing) System.err.println("[dev] shipped ${fns?.size ?: order.size} of ${order.size} functions (${fnBytes.size} bytes)${if (deltaOf != null) ", delta of run $deltaOf" else ""}")
        return Shipment(fnsFile, metaFile, deltaOf, drop)
    }

    /**
     * Evaluate one compiled expression and return its reply.
     *
     * Shares [drain] with [runOnce] rather than having a loop of its own: that
     * loop is where framing-error recovery, EOF and child-crash handling live, and
     * a second copy would be a second place for those to be subtly wrong. The two
     * flows differ only in which frame ends them.
     */
    fun evalOnce(
        fnsFile: File,
        metaFile: File,
        requestId: Long,
        maxDepth: Int,
        maxItems: Int,
        timeoutMs: Long,
        /** Where the expression's own stdout goes. A caller that may run the same
         *  code again (sample's row recovery) holds it back so nothing prints twice. */
        stdout: java.io.OutputStream = System.out,
        /** The runtime session this eval runs in, or null for a stateless one — see
         *  [com.mezze.wire.Eval.session]. A REPL on a cold-spawned runtime still
         *  needs it: null is fresh-per-eval, so without it each line's state would
         *  be discarded before the next. */
        session: String? = null,
    ): com.mezze.wire.EvalResult? {
        stdoutSink = stdout
        send(WireFrame.of(MessageType.EVAL, com.mezze.wire.Eval(
            requestId = requestId,
            fnsCborPath = fnsFile.absolutePath,
            metaCborPath = metaFile.absolutePath,
            maxDepth = maxDepth,
            maxItems = maxItems,
            timeoutMs = timeoutMs,
            session = session,
        )))
        val drained = try { drain() } finally { stdoutSink = System.out }
        return when (drained) {
            is Drained.Eval -> drained.result
            // The runtime died, or answered a run that was never started. Either
            // way there is no value; drain already reported why.
            is Drained.Run -> null
        }
    }

    /** Where STDOUT_DATA goes; System.out except during an [evalOnce] that redirects it. */
    private var stdoutSink: java.io.OutputStream = System.out

    /** Whichever terminal frame [drain] saw first. */
    private sealed interface Drained {
        data class Run(val outcome: RunOutcome) : Drained
        data class Eval(val result: com.mezze.wire.EvalResult) : Drained
    }

    /**
     * Read frames, passing through output and answering requests, until a terminal
     * frame arrives.
     *
     * Terminal means EXITED (a program finished) or EVAL_RESULT (an expression
     * produced a value or a reason it did not). A child crash or an unrecoverable
     * stream is reported here and surfaced as a crashed [RunOutcome].
     */
    private fun drain(): Drained {
        // Consecutive framing-error counter. PROTO_UNKNOWN_TYPE is fully
        // recoverable (length+payload were read correctly, we just don't
        // recognize the tag), and many PROTO_DECODE errors are also
        // recoverable as long as the next length-prefix is still aligned.
        // PROTO_TOO_LARGE desynchronizes the stream and can't be skipped.
        //
        // Bail when we hit too many in a row — the stream is probably
        // unrecoverable and continuing just produces noise.
        var consecutiveFraming = 0
        val maxConsecutive = 5
        while (true) {
            val frame = try {
                val f = WireFrameCodec.read(fromChild)
                consecutiveFraming = 0  // clean read → reset
                f
            } catch (e: java.io.IOException) {
                // Stream was closed underneath us — almost certainly
                // because onExit fired and closed fromChild to unblock
                // this read. Treat as clean EOF; the ?: return below
                // surfaces the child's exit code.
                null
            } catch (e: WireProtocolException) {
                // PROTO_TOO_LARGE means we know the wire is desynchronized
                // (we read a length but won't read the payload). No point
                // trying to skip; the next bytes are mid-payload junk.
                if (e.code == "PROTO_TOO_LARGE") {
                    System.err.println("Error: wire decode failed: ${e.code} ${e.message} — stream unrecoverable")
                    return Drained.Run(RunOutcome(exitCode = 1, reason = "wire_error"))
                }
                consecutiveFraming++
                System.err.println(
                    "[mez] wire frame skipped (${e.code} ${e.message}); " +
                    "continuing (errors in a row: $consecutiveFraming)"
                )
                if (consecutiveFraming >= maxConsecutive) {
                    System.err.println(
                        "Error: $maxConsecutive framing errors in a row, " +
                        "giving up on this run"
                    )
                    return Drained.Run(RunOutcome(exitCode = 1, reason = "wire_error"))
                }
                continue
            } ?: return run {
                // Either the child closed its stdout cleanly (rare —
                // should always send BYE first) or the onExit hook
                // already closed fromChild because the process died.
                // Race: we may see EOF before onExit fires, so wait up to
                // 500 ms for the exit code if it's not in yet.
                if (childExitCode < 0) {
                    try {
                        process.onExit().get(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: Exception) { /* still alive or timeout */ }
                }
                val ec = childExitCode
                if (killing) {
                    // We tore the child down on purpose (reload/quit). EOF here is
                    // expected; say nothing and let the caller end quietly.
                    Drained.Run(RunOutcome(exitCode = if (ec >= 0) ec else 0, reason = "killed"))
                } else if (ec >= 0) {
                    val signal = signalFromExitCode(ec)
                    val msg = if (signal != null) {
                        "${Glyphs.CROSS} the runtime was killed by $signal"
                    } else {
                        "${Glyphs.CROSS} the runtime exited unexpectedly (exit $ec)"
                    }
                    System.err.println(msg)
                    reportChildStderr()
                    Drained.Run(RunOutcome(exitCode = ec, reason = "crashed"))
                } else {
                    System.err.println("${Glyphs.CROSS} the runtime exited unexpectedly")
                    reportChildStderr()
                    Drained.Run(RunOutcome(exitCode = 1, reason = "crashed"))
                }
            }
            when (frame.type) {
                MessageType.LOADED -> {
                    // The child decoded this LOAD and holds its closure: the next
                    // LOAD can be a delta of it.
                    val l = frame.decode<Loaded>()
                    pendingClosure?.let { loadedClosure = l.runId to it }
                    pendingClosure = null
                }
                MessageType.STARTED -> { /* ignore */ }
                MessageType.STDOUT_DATA -> {
                    val d = frame.decode<StdoutData>()
                    stdoutSink.write(d.bytes)
                    stdoutSink.flush()
                }
                MessageType.STDERR_DATA -> {
                    val d = frame.decode<StderrData>()
                    System.err.write(d.bytes)
                    System.err.flush()
                }
                MessageType.EXITED -> {
                    // Race-safe: cancel any pending kill BEFORE returning,
                    // so a slow Ctrl-C escalation timer doesn't fire after
                    // a graceful EXITED arrived. SigintForwarder's
                    // cancelEscalation is a no-op if no timer is armed.
                    signalHandler.cancelEscalation()
                    sigtermForwarder.cancelEscalation()
                    val e = frame.decode<Exited>()
                    val detail = e.detail
                    if (e.reason == "error" && detail != null && detail.message.isNotEmpty()) {
                        System.err.println(detail.message)
                    }
                    return Drained.Run(RunOutcome(exitCode = e.code, reason = e.reason))
                }
                MessageType.ERROR -> {
                    val pe = frame.decode<ProtocolError>()
                    System.err.println("Protocol error: ${pe.code} ${pe.message}")
                    return Drained.Run(RunOutcome(exitCode = 1, reason = "protocol_error"))
                }
                MessageType.LOG -> {
                    // Surface child-runtime logs to stderr.
                    val log = frame.decode<com.mezze.wire.Log>()
                    System.err.println("[runtime ${log.level}] ${log.message}")
                }
                MessageType.STDIN_REQUEST -> {
                    if (System.getenv("MEZZE_DEBUG") != null) {
                        System.err.println("[wire] STDIN_REQUEST received, ensuring forwarder")
                    }
                    // Child asked for stdin. Start the parent-side reader
                    // if not already running. Idempotent.
                    ensureStdinForwarder()
                }
                MessageType.PASSWORD_REQUEST -> {
                    val req = frame.decode<com.mezze.wire.PasswordRequest>()
                    handlePasswordRequest(req)
                }
                MessageType.RAW_MODE_SET -> rawModeManager.enter()
                MessageType.RAW_MODE_UNSET -> rawModeManager.leave()
                MessageType.EVAL_RESULT -> {
                    // Terminal for an expression, as EXITED is for a program.
                    // Output frames for a `perform Console` inside the expression
                    // already went through above, so ordering is preserved.
                    return Drained.Eval(frame.decode())
                }
                else -> {
                    System.err.println("[wire] unexpected frame: ${frame.type}")
                }
            }
        }
    }

    /**
     * Child sent PASSWORD_REQUEST — read a password from the parent's real
     * terminal (no echo) and ship the bytes back via PASSWORD_REPLY. When
     * stdin is piped or redirected (System.console() == null) there's no
     * TTY to disable echo on, so we reply with null and the child surfaces
     * that as `None` to the user program.
     */
    /**
     * Translate a process exit code into a signal name when it matches
     * POSIX's "killed by signal N → exit 128+N" convention. Used when we
     * detect a crashed RuntimeServer so the surfaced error tells the user
     * "killed by SIGKILL" rather than the cryptic "exit 137".
     *
     * Unix shells report this convention; on macOS / Linux it's standard.
     * Returns null for codes that aren't in the 128+N range, or for codes
     * outside the common signals (1, 2, 6, 9, 11, 15) we'd actually see
     * from a RuntimeServer death.
     */
    private fun signalFromExitCode(code: Int): String? {
        if (code !in 129..143) return null
        return when (code - 128) {
            1 -> "SIGHUP"
            2 -> "SIGINT"
            6 -> "SIGABRT"  // e.g. JVM assertion failure
            9 -> "SIGKILL"  // OOM-killer or external kill -9
            11 -> "SIGSEGV"
            15 -> "SIGTERM"
            else -> null
        }
    }

    private fun handlePasswordRequest(req: com.mezze.wire.PasswordRequest) {
        val cons = System.console()
        val value: String? = if (cons == null) {
            null
        } else {
            try {
                val chars = cons.readPassword()
                chars?.let { String(it) }
            } catch (_: Exception) {
                null
            }
        }
        try {
            send(WireFrame.of(MessageType.PASSWORD_REPLY,
                com.mezze.wire.PasswordReply(runId = req.runId, value = value)))
        } catch (_: Exception) {
            // best-effort; if wire is broken, child will eventually fail too
        }
    }

    /**
     * Start (once per session) a thread that reads parent's stdin and
     * forwards bytes to the child as STDIN_DATA frames. Sends STDIN_EOF
     * when System.in returns -1. Subsequent calls are no-ops — the
     * forwarder is shared across runs.
     *
     * The child sends STDIN_REQUEST on the first stdin read of each run;
     * we only need the forwarder once because once running it pumps any
     * available bytes regardless of which run is active. (Run-id on the
     * STDIN_DATA frames is filled in opportunistically; the child's
     * buffer is run-agnostic — bytes that arrive between runs are
     * dropped at run-start via reset.)
     */
    private fun ensureStdinForwarder() {
        if (stdinForwarder != null) return
        synchronized(stdinForwarderLock) {
            if (stdinForwarder != null) return
            val debug = System.getenv("MEZZE_DEBUG") != null
            val thread = Thread({
                if (debug) System.err.println("[wire] stdin forwarder starting")
                val buf = ByteArray(4096)
                try {
                    while (true) {
                        val n = System.`in`.read(buf)
                        if (debug) System.err.println("[wire] stdin read returned $n")
                        if (n < 0) {
                            // Tag EOF with the runId active when we observed EOF
                            // — child uses this to decide whether to push EOF
                            // into the active run's buffer or drop it as stale.
                            val rid = currentRunId.get()
                            try { send(WireFrame.of(MessageType.STDIN_EOF, com.mezze.wire.StdinEof(runId = rid))) } catch (_: Exception) {}
                            if (debug) System.err.println("[wire] sent STDIN_EOF (run $rid)")
                            return@Thread
                        }
                        if (n == 0) continue
                        val chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                        // Tag with the runId active at the moment we shipped
                        // these bytes. If a reload races in between, bytes
                        // from the previous run get correctly attributed and
                        // the child drops them (#243 Race C).
                        val rid = currentRunId.get()
                        try {
                            send(WireFrame.of(MessageType.STDIN_DATA, com.mezze.wire.StdinData(runId = rid, bytes = chunk)))
                            if (debug) System.err.println("[wire] sent STDIN_DATA n=$n run=$rid")
                        } catch (_: Exception) {
                            return@Thread
                        }
                    }
                } catch (e: Exception) {
                    if (debug) System.err.println("[wire] stdin forwarder error: ${e.message}")
                    val rid = currentRunId.get()
                    try { send(WireFrame.of(MessageType.STDIN_EOF, com.mezze.wire.StdinEof(runId = rid))) } catch (_: Exception) {}
                }
            }, "mez-wire-stdin-fwd").apply {
                isDaemon = true
            }
            stdinForwarder = thread
            thread.start()
        }
    }

    fun close() {
        closing = true
        try { signalHandler.uninstall() } catch (_: Exception) {}
        try { winchForwarder.uninstall() } catch (_: Exception) {}
        try { sigtermForwarder.uninstall() } catch (_: Exception) {}
        try { rawModeManager.restore() } catch (_: Exception) {}
        try { send(WireFrame.of(MessageType.QUIT, Quit(reason = "done"))) } catch (_: Exception) {}
        // Drain until BYE or EOF (give it 2s to be polite).
        val deadline = System.currentTimeMillis() + 2000
        try {
            while (System.currentTimeMillis() < deadline) {
                val frame = WireFrameCodec.read(fromChild) ?: break
                if (frame.type == MessageType.BYE) break
            }
        } catch (_: Exception) {}
        try { toChild.close() } catch (_: Exception) {}
        try { process.waitFor() } catch (_: Exception) {}
        try { Runtime.getRuntime().removeShutdownHook(shutdownHook) } catch (_: IllegalStateException) {}
    }

    /** Whether [kill] was called: an end of a run it caused is expected. */
    val killed: Boolean get() = killing

    /**
     * Force-terminate the child now, skipping the graceful QUIT/BYE handshake.
     * Used on RELOAD: a parked server (e.g. `with_graceful_shutdown`) never
     * returns to read a QUIT frame, so [close] would hang on `waitFor()` and the
     * listening socket would not be released. `destroy()` (SIGTERM) then
     * `destroyForcibly()` (SIGKILL) as a backstop guarantees the old run is gone
     * before the fresh one binds.
     */
    fun kill() {
        // Tell any in-flight drain that the child is going down on purpose, so
        // the EOF it is about to hit is reported as a quiet end, not a crash.
        killing = true
        try { signalHandler.uninstall() } catch (_: Exception) {}
        try { winchForwarder.uninstall() } catch (_: Exception) {}
        try { sigtermForwarder.uninstall() } catch (_: Exception) {}
        try { rawModeManager.restore() } catch (_: Exception) {}
        try { toChild.close() } catch (_: Exception) {}
        try {
            process.destroy()
            if (!process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
            }
        } catch (_: Exception) {}
        try { Runtime.getRuntime().removeShutdownHook(shutdownHook) } catch (_: Exception) {}
    }

    @Synchronized
    private fun send(frame: WireFrame) {
        WireFrameCodec.writeFlush(toChild, frame)
    }

    companion object {
        /**
         * How long a spawned runtime may take to dial back. Waiting stops at once
         * when the child exits; this only bounds a child that hangs before it
         * connects. A cold JVM on a loaded machine takes seconds, not minutes.
         */
        private const val CONNECT_TIMEOUT_MS = 180_000L

        /**
         * The `java … com.mezze.interpreter.standalone.RuntimeServer` command,
         * built exactly as [start] does, with [extraArgs] appended as the
         * RuntimeServer's own args (dev-instrumentation flags, or `--listen=…`
         * for a socket host). Shared by the pipe-spawning [start] and the
         * socket-listening `mez serve`. Null (with a message) when no JDK is
         * found.
         */
        fun buildRuntimeCommand(
            currentDir: File,
            extraArgs: List<String> = emptyList(),
            /** The [[app]] being run: its `jvm` and `engine` settings apply. Null → the selected app. */
            appName: String? = null,
            /** How the runtime reaches its parent (`--connect=<port>`); after [extraArgs], and no tools jars. */
            transportArgs: List<String> = emptyList(),
        ): List<String>? {
            val resolved = com.mezze.language.cli.GraalvmResolver.resolve()
            com.mezze.language.cli.GraalvmResolver.runFailure(resolved)?.let { failure ->
                System.err.println("${Glyphs.CROSS} ${failure.message}")
                System.err.println("    ${failure.hint}")
                return null
            }
            val java = resolved.javaExe
                ?: JvmLauncher.findJava()
                ?: run {
                    System.err.println("${Glyphs.CROSS} no JDK 21+ found — see `mez doctor`")
                    return null
                }
            val baseClasspath = JvmLauncher.buildClasspath()
            val withTools = if (extraArgs.isNotEmpty()) {
                val toolsDir = com.mezze.language.cli.MezzeHome.toolsDir
                val toolJars = toolsDir.listFiles { f -> f.name.endsWith(".jar") }
                    ?.joinToString(File.pathSeparator) { it.absolutePath }
                    ?: ""
                if (toolJars.isNotEmpty()) "$baseClasspath${File.pathSeparator}$toolJars" else baseClasspath
            } else baseClasspath
            val polyglotJvmCp = com.mezze.language.cli.`package`.PolyglotResolver
                .resolveJvmClasspath(currentDir)
            val resolvedJarsReport = com.mezze.language.cli.`package`.ResolvedJarsClasspath.collect(currentDir)
            for (w in resolvedJarsReport.warnings) System.err.println("[mez] $w")
            // Pinned dependencies absent from the cache are fatal: booting the
            // runtime without them produces a classpath that silently drops a
            // language/library and fails far downstream (e.g. every guest eval
            // returns an error). Stop with one actionable line instead.
            resolvedJarsReport.missingSyncMessage()?.let { msg ->
                System.err.println("${Glyphs.CROSS} $msg")
                return null
            }
            // The resolved jars go on as ONE merged jar (JarSet) — the same jar
            // `mez sync`'s GraalPy and `mez build`'s app run with.
            val resolvedJarsCp = if (resolvedJarsReport.jars.isEmpty()) "" else {
                val runtimeJar = JvmLauncher.findRuntimeJar()
                    ?: error("mezze-runtime.jar not found in ~/.mezze/lib/ or sibling locations. Reinstall mez.")
                try {
                    com.mezze.language.cli.`package`.JarSet.ensure(resolvedJarsReport.jars, runtimeJar) {
                        System.err.println("[mez] $it")
                    }!!.jar.absolutePath
                } catch (e: java.io.IOException) {
                    System.err.println("${Glyphs.CROSS} could not pack the dependency jars into one: ${e.message ?: e.javaClass.simpleName}")
                    return null
                }
            }
            val classpath = buildString {
                append(withTools)
                if (polyglotJvmCp.isNotEmpty()) {
                    append(File.pathSeparator)
                    append(polyglotJvmCp.joinToString(File.pathSeparator))
                }
                if (resolvedJarsCp.isNotEmpty()) {
                    append(File.pathSeparator)
                    append(resolvedJarsCp)
                }
            }
            val command = mutableListOf(java.absolutePath)
            command.addAll(runtimeJvmArgs(appName))
            command.add("-Dmezze.project.root=${currentDir.absolutePath}")
            command.add("-cp"); command.add(classpath)
            command.add("com.mezze.interpreter.standalone.RuntimeServer")
            command.addAll(extraArgs)
            command.addAll(transportArgs)
            return command
        }

        /**
         * The runtime JVM's options: the ones it needs, then the app's configured
         * ones (Mezze.toml `jvm`, then MEZZE_JAVA_OPTS, then `--jvm-opt` — later
         * wins), then its engine options as `-Dpolyglot.<opt>=<v>`, which
         * RuntimeServer applies last. [appName] null → the selected app.
         */
        internal fun runtimeJvmArgs(appName: String?): List<String> {
            val config = com.mezze.language.cli.config.ActiveConfig.current
                ?: return jvmArgs() + System.getenv("MEZZE_JAVA_OPTS").orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }
            val (userJvm, engine) = config.runtimeFor(appName ?: config.selectedApp?.name?.value)
            // userJvm already holds MEZZE_JAVA_OPTS in its place (between Mezze.toml and the flags).
            return jvmArgs() + userJvm + engine.map { (k, v) -> "-Dpolyglot.$k=$v" }
        }

        fun start(
            currentDir: File,
            timing: Boolean,
            t0: Long,
            devFlags: List<String> = emptyList(),
            appName: String? = null,
        ): WireSession? {
            fun ms() = (System.nanoTime() - t0) / 1_000_000

            // The protocol runs on a loopback socket the child dials back to,
            // never on its stdout: the JVM prints there on its own
            // (`-XX:+PrintCommandLineFlags`, `-Xlog`), and those bytes in a frame
            // stream failed the handshake (PROTO_TOO_LARGE). See WireConnectBack.
            val acceptor = com.mezze.wire.WireConnectBack.Acceptor.open()

            // Build the child command the same way a socket host does, so the
            // one classpath/JDK-resolution path serves both transports.
            val command = buildRuntimeCommand(currentDir, devFlags, appName,
                transportArgs = listOf(acceptor.childArg())) ?: run { acceptor.close(); return null }

            // PIPE (not INHERIT) the child's stderr: the child's normal user
            // output rides the wire as STDERR_DATA frames, so fd 2 only ever
            // carries the pre-wire fatal path (a RuntimeServer startup crash or a
            // Truffle/libgraal init failure). Capturing it lets us show a graceful
            // message by default and the raw trace only under --verbose, instead
            // of dumping a JVM stack trace straight to the terminal.
            //
            // The child's STDOUT is the user's: the program's own output arrives
            // as STDOUT_DATA frames, so what reaches fd 1 directly is what the JVM
            // printed (an option the user asked for), passed straight through.
            val process = ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.PIPE)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                // A configured project store reaches the runtime (profile output) as MEZZE_STORE_DIR.
                .apply { environment().putAll(com.mezze.language.cli.config.ActiveConfig.childEnv()) }
                .apply { environment()[com.mezze.wire.WireConnectBack.TOKEN_ENV] = acceptor.token }
                .start()
            val hook = Thread { if (process.isAlive) process.destroy() }
            Runtime.getRuntime().addShutdownHook(hook)
            // Nothing reads the child's stdin; its input arrives as STDIN_DATA frames.
            try { process.outputStream.close() } catch (_: java.io.IOException) {}

            val stderrTail = StderrTail(process.errorStream)
            val socket = try {
                acceptor.accept(process::isAlive, CONNECT_TIMEOUT_MS)
            } finally {
                acceptor.close()
            }
            if (socket == null) {
                try { process.onExit().get(500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
                if (process.isAlive) process.destroyForcibly()
                System.err.println("${Glyphs.CROSS} the runtime failed to start")
                stderrTail.report()
                try { Runtime.getRuntime().removeShutdownHook(hook) } catch (_: IllegalStateException) {}
                return null
            }

            if (timing) System.err.println("[${ms()}ms] RuntimeServer spawned")
            return open(process, socket.getOutputStream(), socket.getInputStream(), hook, timing, stderrTail)
                ?.also { if (timing) System.err.println("[${ms()}ms] handshake complete") }
        }

        /**
         * The session with [process], over the connection it dialled back on, once the handshake agrees — or null,
         * having said why.
         *
         * A handshake failure is the classic runtime-startup crash symptom (e.g. a Truffle/libgraal init mismatch):
         * the child JVM dies before WELCOME. That is said gracefully, with the captured stderr (the raw trace only
         * under --verbose), instead of silently returning null and leaving the user with nothing to act on. A
         * runtime REFUSED — another hash encoding, a rejected HELLO — did start: the refusal says what is wrong and
         * what to do, and "the runtime failed to start" under it would only mislead.
         */
        internal fun open(
            process: Process,
            out: java.io.OutputStream,
            input: java.io.InputStream,
            hook: Thread,
            timing: Boolean,
            stderrTail: StderrTail?,
        ): WireSession? {
            val session = WireSession(process, BufferedOutputStream(out), BufferedInputStream(input), hook, timing)
            stderrTail?.let(session::captureStderr)
            session.agreedCapabilities = session.handshake() ?: run {
                if (!session.refused) {
                    // Give the child's exit + stderr drain a beat to settle so the
                    // captured message is complete before we report it.
                    try { process.onExit().get(500, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
                    System.err.println("${Glyphs.CROSS} the runtime failed to start")
                    session.reportChildStderr()
                }
                session.close()
                return null
            }
            return session
        }

        /**
         * The runtime's JVM options. No fixed heap size: the program a user runs is as large as it is, so the heap may
         * grow to a share of the machine's memory (the JVM's own default is a quarter of it). The app's own options
         * ([runtimeJvmArgs]: Mezze.toml `jvm`, MEZZE_JAVA_OPTS, `--jvm-opt`) come after these, and the JVM takes the
         * last word on an option given twice.
         */
        internal fun jvmArgs(): List<String> = listOf(
            BuildCommand.HEAP_OPT,
            "--enable-native-access=ALL-UNNAMED",
            "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "--add-opens=java.base/java.nio=ALL-UNNAMED",
            "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-modules=jdk.incubator.vector",
            "--sun-misc-unsafe-memory-access=allow",
            "-Dpolyglot.engine.WarnInterpreterOnly=false",
            // BUG 78 (see BuildCommand DEFAULT_OPTS): Truffle's virtual-thread mount hook recurses
            // through MethodHandle customisation; a fiber scheduler mounts often enough to hit it.
            "-Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1",
        )
    }

    /** Send HELLO, await WELCOME. Returns the agreed capability set, or null on failure. */
    /** Whether the handshake ended in a refusal, said already: the runtime started, and is not the one to use. */
    private var refused = false

    private fun handshake(): List<String>? {
        // Parent owns the real terminal. Capture isatty/term info now so
        // the child's `is_tty` / `term_size` natives can serve it without
        // needing direct OS access (their fd 0 is the wire, not a TTY).
        val cons = System.console()
        val stdinIsTty = cons != null
        val stdoutIsTty = cons != null  // best-effort proxy; System.console() needs both
        val stderrIsTty = cons != null
        // Initial terminal dimensions. Prefer LINES/COLUMNS env vars if
        // set (shells like bash/zsh export them on resize); else ask stty
        // directly. Live updates ride in on SIGWINCH via WinchForwarder
        // after handshake.
        var termRows = System.getenv("LINES")?.toIntOrNull() ?: 0
        var termCols = System.getenv("COLUMNS")?.toIntOrNull() ?: 0
        if (termRows == 0 || termCols == 0) {
            try {
                val proc = ProcessBuilder("stty", "size")
                    .redirectInput(java.io.File("/dev/tty"))
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText().trim()
                proc.waitFor()
                val parts = out.split(Regex("\\s+"))
                if (parts.size >= 2) {
                    termRows = parts[0].toIntOrNull() ?: termRows
                    termCols = parts[1].toIntOrNull() ?: termCols
                }
            } catch (_: Exception) { /* stay 0 */ }
        }
        val term = System.getenv("TERM") ?: ""
        send(WireFrame.of(MessageType.HELLO, Hello(
            versionMajor = WireProtocol.PROTOCOL_VERSION_MAJOR,
            versionMinor = WireProtocol.PROTOCOL_VERSION_MINOR,
            capabilities = WireRunner.ADVERTISED_CAPABILITIES,
            client = "mez-dev",
            isattyStdin = stdinIsTty,
            isattyStdout = stdoutIsTty,
            isattyStderr = stderrIsTty,
            termRows = termRows,
            termCols = termCols,
            term = term,
            mezVersion = RuntimeHandshake.mezVersion,
            hashScheme = RuntimeHandshake.hashScheme,
        )))
        val reply = try {
            WireFrameCodec.read(fromChild)
        } catch (e: WireProtocolException) {
            System.err.println("Error: wire handshake failed: ${e.code} ${e.message}")
            return null
        } ?: run {
            System.err.println("Error: RuntimeServer exited before WELCOME")
            return null
        }
        return when (reply.type) {
            MessageType.WELCOME -> {
                val welcome = reply.decode<Welcome>()
                // A runtime older than its own refusal says WELCOME to anything: refuse it here.
                RuntimeHandshake.refusal(welcome)?.let { why ->
                    System.err.println("${Glyphs.CROSS} ${RuntimeHandshake.withRuntimePath(why)}")
                    refused = true
                    return null
                }
                welcome.agreedCapabilities
            }
            MessageType.REJECT -> {
                System.err.println("${Glyphs.CROSS} ${RuntimeHandshake.rejected(reply.decode<Reject>())}")
                refused = true
                null
            }
            else -> {
                System.err.println("Error: expected WELCOME after HELLO, got ${reply.type}")
                null
            }
        }
    }
}

/**
 * Forward SIGINT (Ctrl-C) in the parent to an INTERRUPT frame in the
 * child, then escalate to process kill if the child doesn't respond.
 *
 * Flow per Ctrl-C:
 *   1. Send INTERRUPT frame. Child cancels via Truffle.interrupt
 *      and sends EXITED reason=interrupted.
 *   2. Start a deadline timer (default 5 s, override via
 *      MEZZE_INTERRUPT_TIMEOUT_MS env var). If EXITED arrives in
 *      time, [cancelEscalation] is called and the timer is cancelled.
 *   3. If the deadline fires (user code is in a tight loop with no
 *      safepoints, or polyglot ignored cancel), call
 *      process.destroyForcibly(). This closes the pipe; parent's
 *      drainUntilExited sees EOF and surfaces as reason=crashed.
 *
 * Second Ctrl-C inside the grace window also escalates immediately
 * — same "tap to stop, double-tap to kill" UX as common dev tools.
 */
private class SigintForwarder(
    private val toChild: OutputStream,
    private val process: Process,
    /**
     * Watch-mode quit hook. When set (only `mez dev` watch mode sets it), the
     * FIRST Ctrl-C means "quit the whole dev session": we forward INTERRUPT to
     * stop the running program AND invoke [onQuit] so the watch loop unblocks
     * from `events.take()` and returns (its `finally` closes the child).
     *
     * WHY THIS IS NEEDED: we disable native-image's own exit handlers
     * (`-H:-InstallExitHandlers`) so THIS forwarder controls Ctrl-C. That
     * fixed the "child left running" bug, but the parent's watch loop has no
     * other exit path — without this hook it would hang after the interrupt.
     * In `--no-watch` [onQuit] stays null: Ctrl-C interrupts the single run
     * and `runOnce` returns on its own.
     */
    @Volatile private var onQuit: (() -> Unit)? = null,
) {
    fun setQuitHook(hook: () -> Unit) { onQuit = hook }

    private var previous: sun.misc.SignalHandler? = null
    @Volatile private var pendingEscalation: java.util.concurrent.ScheduledFuture<*>? = null
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mez-interrupt-timer").apply { isDaemon = true }
    }

    private val timeoutMs: Long =
        System.getenv("MEZZE_INTERRUPT_TIMEOUT_MS")?.toLongOrNull()?.coerceAtLeast(100L) ?: 5_000L

    private val handler = sun.misc.SignalHandler {
        // Second Ctrl-C while we're already waiting → escalate now.
        val already = pendingEscalation
        if (already != null && !already.isDone) {
            already.cancel(false)
            kill("user pressed Ctrl-C twice")
            onQuit?.invoke()
            return@SignalHandler
        }
        try {
            val frame = WireFrame.of(MessageType.INTERRUPT, Interrupt())
            synchronized(toChild) {
                WireFrameCodec.writeFlush(toChild, frame)
            }
        } catch (_: Exception) {
            // Wire write failed — child is probably already dead; bail.
            onQuit?.invoke()
            return@SignalHandler
        }
        pendingEscalation = timer.schedule(
            { kill("graceful interrupt timed out after ${timeoutMs}ms") },
            timeoutMs,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        // Watch mode: a single Ctrl-C quits the session. Unblock the watch
        // loop now — the interrupt already told the child to stop.
        onQuit?.invoke()
    }

    /** Called by WireSession when EXITED arrives — cancel any pending kill. */
    fun cancelEscalation() {
        pendingEscalation?.cancel(false)
        pendingEscalation = null
    }

    private fun kill(reason: String) {
        try {
            if (process.isAlive) {
                System.err.println("[mez] $reason; killing runtime")
                process.destroyForcibly()
            }
        } catch (_: Exception) {}
    }

    fun install() {
        try {
            previous = sun.misc.Signal.handle(sun.misc.Signal("INT"), handler)
        } catch (_: Throwable) {
            // sun.misc may not be available — graceful degradation
        }
    }

    fun uninstall() {
        try {
            previous?.let { sun.misc.Signal.handle(sun.misc.Signal("INT"), it) }
        } catch (_: Throwable) {}
        try { timer.shutdownNow() } catch (_: Exception) {}
    }
}

/**
 * SIGWINCH handler: when the user resizes the terminal the parent receives
 * SIGWINCH from the OS; we read the new rows/cols and ship a WINCH frame
 * to the child so `Stdin.term_size` reflects the live size. Without this,
 * the child's term-size snapshot is frozen at handshake values and any
 * user-program TUI render after a resize draws at the old dimensions.
 *
 * The "WINCH" signal name isn't part of the Java POSIX signal contract,
 * but sun.misc.Signal accepts it on Unix JVMs. Windows JVMs throw — we
 * swallow that and the feature degrades to "no live updates" (initial
 * handshake values stay sticky).
 *
 * We read TIOCGWINSZ-style values from `stty size` since JVM has no
 * portable getwinsize API. That spawns a process per SIGWINCH — small
 * cost for a UI-rate event (typically < 1 per second during a drag).
 */
private class WinchForwarder(private val toChild: OutputStream) {
    private var previous: sun.misc.SignalHandler? = null

    private val handler = sun.misc.SignalHandler {
        val (rows, cols) = readSize() ?: return@SignalHandler
        try {
            val frame = WireFrame.of(MessageType.WINCH, com.mezze.wire.Winch(rows = rows, cols = cols))
            synchronized(toChild) {
                WireFrameCodec.writeFlush(toChild, frame)
            }
        } catch (_: Exception) {
            // Child dead or wire torn — give up quietly; next handshake
            // ships fresh values anyway.
        }
    }

    private fun readSize(): Pair<Int, Int>? {
        return try {
            // `stty size` writes "<rows> <cols>" on stdout when stdin is
            // a TTY. We bind /dev/tty as stdin so it works even if the
            // JVM's own stdin is piped (which it is under `mez exec`).
            val proc = ProcessBuilder("stty", "size")
                .redirectInput(java.io.File("/dev/tty"))
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            val parts = out.split(Regex("\\s+"))
            if (parts.size < 2) return null
            val r = parts[0].toIntOrNull() ?: return null
            val c = parts[1].toIntOrNull() ?: return null
            r to c
        } catch (_: Exception) {
            null
        }
    }

    fun install() {
        try {
            previous = sun.misc.Signal.handle(sun.misc.Signal("WINCH"), handler)
        } catch (_: Throwable) {
            // Non-Unix JVM or SIGWINCH unavailable — initial handshake
            // values stick, no live updates. Acceptable degradation.
        }
    }

    fun uninstall() {
        try {
            previous?.let { sun.misc.Signal.handle(sun.misc.Signal("WINCH"), it) }
        } catch (_: Throwable) {}
    }
}

/**
 * SIGTERM handler: when systemd / Docker / Kubernetes / `kill <pid>`
 * sends SIGTERM to the mez parent process, we forward it as a SIGNAL
 * frame so the child can drain stdout/stderr and close its Polyglot
 * context cleanly before the OS escalates to SIGKILL (default 10 s on
 * most schedulers). Without this, the parent dies on default JVM
 * SIGTERM handling and orphans the child mid-eval — partial output,
 * undefined exit code, ugly logs.
 *
 * Mechanism mirrors SigintForwarder: ship the frame, arm a grace timer,
 * cancel the timer when EXITED arrives. The grace window matches
 * MEZZE_INTERRUPT_TIMEOUT_MS (default 5 s) — slightly shorter than the
 * typical 10 s supervisor SIGKILL deadline so we have headroom.
 *
 * No "double tap to kill" UX here — a second SIGTERM from a supervisor
 * is rare and usually means the supervisor lost patience; we don't
 * need to escalate ourselves. The grace timer handles that case.
 */
private class SigtermForwarder(
    private val toChild: OutputStream,
    private val process: Process,
) {
    private var previous: sun.misc.SignalHandler? = null
    @Volatile private var pendingEscalation: java.util.concurrent.ScheduledFuture<*>? = null
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mez-sigterm-timer").apply { isDaemon = true }
    }

    private val timeoutMs: Long =
        System.getenv("MEZZE_INTERRUPT_TIMEOUT_MS")?.toLongOrNull()?.coerceAtLeast(100L) ?: 5_000L

    /** Run first on SIGTERM: the session marks the exit as asked for, and `mez dev`
     *  quits instead of watching on with a stopped runtime. */
    @Volatile var onTerm: (() -> Unit)? = null

    private val handler = sun.misc.SignalHandler {
        try { onTerm?.invoke() } catch (_: Exception) {}
        try {
            val frame = WireFrame.of(MessageType.SIGNAL, com.mezze.wire.Signal(name = "SIGTERM"))
            synchronized(toChild) {
                WireFrameCodec.writeFlush(toChild, frame)
            }
        } catch (_: Exception) {
            // Wire dead — child probably already gone; let JVM run its
            // default SIGTERM behaviour (terminate).
            return@SignalHandler
        }
        pendingEscalation = timer.schedule(
            { kill("graceful SIGTERM timed out after ${timeoutMs}ms") },
            timeoutMs,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
    }

    /** Called by WireSession when EXITED arrives — cancel pending kill. */
    fun cancelEscalation() {
        pendingEscalation?.cancel(false)
        pendingEscalation = null
    }

    private fun kill(reason: String) {
        try {
            if (process.isAlive) {
                System.err.println("[mez] $reason; killing runtime")
                process.destroyForcibly()
            }
        } catch (_: Exception) {}
    }

    fun install() {
        try {
            previous = sun.misc.Signal.handle(sun.misc.Signal("TERM"), handler)
        } catch (_: Throwable) {
            // sun.misc unavailable / Windows / sandbox — graceful
            // degradation: JVM default SIGTERM handling kicks in (die).
        }
    }

    fun uninstall() {
        try {
            previous?.let { sun.misc.Signal.handle(sun.misc.Signal("TERM"), it) }
        } catch (_: Throwable) {}
        try { timer.shutdownNow() } catch (_: Exception) {}
    }
}

/**
 * Manages the parent terminal's raw-mode state on behalf of child requests
 * (#240). The child sends RAW_MODE_SET to enter (disable canonical line
 * buffering + echo so single keypresses are visible to the user program),
 * RAW_MODE_UNSET to leave. The trickiest part is *restoring* termios:
 *
 *   - User-program crash mid-eval → close() restores via restore()
 *   - Ctrl-C (SIGINT) → SigintForwarder triggers graceful shutdown,
 *     close() restores
 *   - SIGTERM → SigtermForwarder same path, close() restores
 *   - mez parent itself crashes → JVM shutdown hook restores
 *   - Unexpected hard kill (SIGKILL) → can't restore, terminal is hosed.
 *     User runs `stty sane` to recover. Documented limitation.
 *
 * Implementation: capture termios state via `stty -g < /dev/tty` (returns
 * an opaque restore string), run `stty raw -echo < /dev/tty` to enter raw
 * mode. On exit, run `stty <saved> < /dev/tty`. Idempotent: enter()
 * doesn't re-snapshot if already in raw mode; leave()/restore() are no-ops
 * if not currently in raw mode.
 */
private class RawModeManager {
    @Volatile private var savedState: String? = null
    private val shutdownHook = Thread { restore() }
    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun ensureShutdownHook() {
        if (installed.compareAndSet(false, true)) {
            try { Runtime.getRuntime().addShutdownHook(shutdownHook) } catch (_: Throwable) {}
        }
    }

    @Synchronized fun enter() {
        if (savedState != null) return  // already in raw mode
        ensureShutdownHook()
        val state = sttyGet() ?: return  // not a TTY → silently no-op
        savedState = state
        runStty("raw", "-echo")
    }

    @Synchronized fun leave() {
        val state = savedState ?: return  // not in raw mode → no-op
        runStty(state)
        savedState = null
    }

    /**
     * Best-effort restore on session close / shutdown hook. Distinct from
     * leave() because we want both close() and the shutdown hook to be
     * safe to call without coordination — only one actually does work.
     */
    fun restore() {
        leave()
        try { Runtime.getRuntime().removeShutdownHook(shutdownHook) } catch (_: IllegalStateException) {}
    }

    /** Read termios state as an opaque restore string. Returns null on non-TTY. */
    private fun sttyGet(): String? {
        return try {
            val proc = ProcessBuilder("stty", "-g")
                .redirectInput(java.io.File("/dev/tty"))
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val ec = proc.waitFor()
            if (ec != 0 || out.isEmpty()) null else out
        } catch (_: Exception) { null }
    }

    /** Apply stty flags against /dev/tty. Silent on failure. */
    private fun runStty(vararg flags: String) {
        try {
            val cmd = mutableListOf("stty")
            cmd.addAll(flags)
            ProcessBuilder(cmd)
                .redirectInput(java.io.File("/dev/tty"))
                .redirectErrorStream(true)
                .start()
                .waitFor()
        } catch (_: Exception) {}
    }
}

