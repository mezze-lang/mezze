package com.mezze.interpreter.standalone

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.truffleir.FunctionIR
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.Source
import java.io.File
import java.io.PrintStream

/**
 * Execute an AOT-embedded Mezze app — the FunctionIR closure and
 * performer records are already live in the image heap via
 * [EmbeddedApp].
 *
 * Cold-start path: read static fields → build Truffle engine →
 * register functions with [MezzeLanguage] → eval. No SQLite, no
 * JDBC, no resource decode.
 */
object EmbeddedExec {

    @JvmStatic
    @JvmOverloads
    fun run(args: List<String>, timing: Boolean, t0: Long, engineAhead: java.util.concurrent.Future<Engine>? = null) {
        fun mark(label: String) {
            if (timing) System.err.println("[${(System.nanoTime() - t0) / 1_000_000}ms] $label")
        }

        val embedded = com.mezze.interpreter.standalone.EmbeddedApp
        check(embedded.present) { "EmbeddedExec.run called but EmbeddedApp.present is false" }

        // Stdlib snapshot check (#202, relaxed in #native-image).
        //
        // The embedded app's FunctionIR closure is self-contained:
        // NativeBuildPath.computeReachableClosure includes every stdlib
        // function the app transitively references. So the runtime
        // doesn't need StdlibRuntimeData to be present — all needed
        // functions are already in `embedded.functions`.
        //
        // On JVM, the stdlib snapshot IS available in the jar (bundled
        // from mezze-runtime.jar). On native, it may be absent because
        // native-classpath.zip's per-library jars don't carry the
        // generated CBOR. Either way the app runs correctly.
        //
        // Log a diagnostic when missing (helps debug unexpected misses)
        // but don't abort — the closure covers everything needed.
        // Asked only under MEZZE_DEBUG: the question reads the snapshot, and a
        // built app's program never needs it.
        if (System.getenv("MEZZE_DEBUG") != null && !com.mezze.language.stdlib.StdlibRuntimeData.present) {
            val nonStrict = System.getenv("MEZZE_STDLIB_NONSTRICT")?.let {
                it == "1" || it.equals("true", ignoreCase = true)
            } ?: false
            if (!nonStrict) {
                System.err.println(
                    "[mezze] stdlib snapshot not present — using embedded closure only. " +
                    "This is expected: a built app (jar or native) carries its closure, not the snapshot."
                )
            }
        }

        val program = embedded.program ?: com.mezze.interpreter.runtime.ClosedProgram.of(embedded.functions)
        // While the engine builds: decode what the start decodes first (the entry,
        // its wrapper, the performers), which also readies the decoder itself.
        program.prefetch(embedded.entryHash, embedded.performerRecords)
        if (engineAhead != null && !engineAhead.isDone) {
            linkAhead()
            lookAheadNatives(program, embedded.performerRecords)
            // What the eager compile walks to, decoded while there is still time.
            if (!"0".equals(System.getenv("MEZZE_EAGER")) && !engineAhead.isDone) program.prefetchReachable(embedded.entryHash)
        }
        onProgramThread {
            executeWithTruffle(
                program = program,
                performers = embedded.performerRecords,
                entryHash = embedded.entryHash,
                args = args,
                timing = timing,
                t0 = t0,
                engineAhead = engineAhead,
            )
        }
    }

    /**
     * Stack given to the thread the program runs on, when the user has not chosen one.
     *
     * WHY: a Mezze call that is not inlined occupies a Truffle frame of roughly 1.5-2 KB,
     * so the JVM's default 1 MB thread stack held about 450 of them — `fib`, a tree walk
     * or any ordinary non-tail recursion died with "Resource exhausted: Stack overflow"
     * at a depth Java reaches eighteen times over untuned (bench/cases/surface row 37
     * overflowed at depth 480; Java was fine at 8 192).
     *
     * WHY 64 MB AND NOT MORE. The first version used 256 MB, which reached depth 400 000
     * — and turned a RUNAWAY recursion from an instant error into SIXTY SECONDS and
     * 3.3 GB before the process died without a message, because unwinding a stack that
     * deep is itself enormous. Measured, time for a never-terminating recursion to fail
     * cleanly against the depth that still works:
     *
     *     stack     runaway fails in     depth reached
     *      1 MB          instantly            ~450      (the old default)
     *     16 MB            0.6 s            > 5 000
     *     32 MB            0.9 s           > 20 000
     *     64 MB            1.8 s           > 20 000
     *    256 MB       60 s, no error      > 400 000
     *
     * It is address space, not memory — pages are committed as the stack grows — and only
     * this one thread has it: raising `-Xss` would have given the same reservation to
     * every platform thread the runtime starts.
     */
    private const val PROGRAM_STACK_BYTES = 64L * 1024 * 1024

    /**
     * Run [body] — context build, program, context close — on a thread with
     * [PROGRAM_STACK_BYTES] of stack, and wait for it. Everything that used to happen on
     * the JVM's main thread still happens on ONE thread, in the same order; only that
     * thread's stack differs. A user who passed `-Xss` has made their own choice, and
     * then the body simply runs where it always did.
     */
    private fun onProgramThread(body: () -> Unit) {
        val userChoseStack = try {
            java.lang.management.ManagementFactory.getRuntimeMXBean().inputArguments.any { it.startsWith("-Xss") || it.startsWith("-XX:ThreadStackSize") }
        } catch (_: Throwable) { false }
        if (userChoseStack) { body(); return }
        var failure: Throwable? = null
        val t = Thread(null, {
            try { body() } catch (e: Throwable) { failure = e }
        }, "mezze-main", PROGRAM_STACK_BYTES)
        t.start()
        t.join()
        failure?.let { throw it }
    }

    /**
     * Resolve the currently-running binary's file path for sidecar
     * asset discovery. Mirrors `MezzeAppMain.resolveSelfExe` but
     * lives here so EmbeddedExec doesn't reach into MezzeAppMain's
     * privates. Returns null when the JVM refuses to disclose argv[0]
     * (rare — every mainstream JDK 17+ implements ProcessHandle).
     */
    /** The jar this class was loaded from, when it is a jar (a built app); null in a native image. */
    private fun appJar(): File? = try {
        EmbeddedExec::class.java.protectionDomain?.codeSource?.location?.toURI()
            ?.let { File(it) }?.takeIf { it.isFile && it.name.endsWith(".jar") }
    } catch (_: Throwable) { null }

    private fun resolveSelfExe(): File? {
        try {
            val cmd = java.lang.ProcessHandle.current().info().command().orElse(null)
            if (cmd != null) {
                val f = File(cmd)
                if (f.isFile) return f
            }
        } catch (_: Throwable) { /* fall through */ }
        try {
            val proc = File("/proc/self/exe")
            if (proc.exists()) {
                val resolved = proc.toPath().toRealPath().toFile()
                if (resolved.isFile) return resolved
            }
        } catch (_: Throwable) { /* fall through */ }
        return null
    }

    /**
     * Where profile / coverage / allocation outputs go. Defaults to
     * the current directory; override via `MEZZE_OUTPUT_DIR`.
     */
    private fun outputDir(): File {
        val override = System.getenv("MEZZE_OUTPUT_DIR")
        return if (override != null && override.isNotBlank()) File(override) else File(".")
    }

    /**
     * Build the engine on a thread of its own, from the very start of `main`:
     * it is the longest step of a start (~200 ms of Truffle and JVMCI start-up)
     * and needs nothing from the app, so the app's IR is read, indexed and its
     * entry decoded while it builds. Instrumentation flags are honoured as they
     * were — they are all read from [args].
     */
    @JvmStatic
    fun startEngine(args: List<String>, timing: Boolean, t0: Long): java.util.concurrent.Future<Engine> {
        val f = java.util.concurrent.FutureTask { buildEngine(args, timing, t0) }
        val t = Thread(f, "mezze-engine").apply { isDaemon = true; start() }
        return EngineAhead(f, t)
    }

    /**
     * The engine being built on [thread]; [get] also returns when that thread dies
     * without a result.
     *
     * The task records what its build throws, but a failure can still kill the
     * thread before the task is complete: out of heap, recording the error itself
     * allocates. `main` then waited on the task forever (a `-Xmx6m` start hung
     * about one run in twenty after printing its out-of-memory line).
     */
    internal class EngineAhead<T>(
        private val task: java.util.concurrent.FutureTask<T>,
        private val thread: Thread,
    ) : java.util.concurrent.Future<T> by task {
        override fun get(): T {
            while (true) {
                try {
                    return task.get(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                    // A dead thread can still have completed the task just before; the next get returns it.
                    if (!thread.isAlive && !task.isDone) throw EngineThreadDied()
                }
            }
        }
    }

    /** The engine's thread ended without building the engine or recording why. */
    internal class EngineThreadDied : IllegalStateException("the engine's thread ended without building the engine")

    /**
     * Load and link (verify) the runtime's largest classes while the engine is
     * still building — every program's first call needs them, and verifying
     * ~1.3 MB of bytecode was on the start's critical path after the engine.
     * Linking runs no static initialiser. A class not found (renamed) is skipped.
     */
    private fun linkAhead() {
        val cl = EmbeddedExec::class.java.classLoader
        for (name in AHEAD) {
            try { Class.forName(name, false, cl).declaredConstructors } catch (_: Throwable) {}
        }
    }

    /**
     * Look up the natives the performers' ops call (two calls deep): their groups
     * load now, while the engine builds, and a native that brings up a slow
     * subsystem (Helidon's server or client) starts it on its own thread
     * (NativeDispatch.WARMUPS) instead of on the program's thread at its first call.
     */
    private fun lookAheadNatives(program: com.mezze.interpreter.runtime.ClosedProgram, performers: List<Array<String>>) {
        try {
            val ops = ArrayList<FunctionIR>()
            for (pr in performers) {
                var i = 2
                while (i + 1 < pr.size) { program.function(com.mezze.language.typedast.Hash(pr[i]))?.let { ops.add(it) }; i += 2 }
            }
            val natives = com.mezze.interpreter.runtime.ReachabilityWalker.nativesCalled(ops, { program.function(it) }, 2)
            for (n in natives) com.mezze.interpreter.nodes.builtin.NativeDispatch.lookAhead(n)
        } catch (_: Throwable) {
            // Only ever an early start of work the program does anyway.
        }
    }

    private val AHEAD = listOf(
        "com.mezze.interpreter.bytecode.MezzeBytecodeRootNodeGen",
        "com.mezze.interpreter.bytecode.MezzeBytecodeRootNodeGen\$CachedBytecodeNode",
        "com.mezze.interpreter.bytecode.MezzeBytecodeRootNodeGen\$UncachedBytecodeNode",
        "com.mezze.interpreter.bytecode.MezzeBytecodeRootNodeGen\$Builder",
        "com.mezze.interpreter.bytecode.BytecodeCompiler",
        "com.mezze.interpreter.nodes.builtin.NativeDispatch",
        "com.mezze.interpreter.runtime.MezzeContext",
        "com.mezze.interpreter.compiler.PipelineRunner",
    )

    private fun joinEngine(f: java.util.concurrent.Future<Engine>): Engine = try {
        f.get()
    } catch (e: java.util.concurrent.ExecutionException) {
        throw e.cause ?: e
    }

    private fun buildEngine(args: List<String>, timing: Boolean, t0: Long): Engine {
        fun mark(label: String) {
            if (timing) System.err.println("[${(System.nanoTime() - t0) / 1_000_000}ms] $label")
        }
        System.setProperty("polyglot.engine.WarnInterpreterOnly", "false")
        // Suppress chatty Truffle log output UNLESS the user asked for a
        // trace — trace events route through the polyglot logger and would be
        // eaten by level=OFF. (#515)
        //
        // EVERY trace flag has to be listed here, not just
        // MEZZE_TRACE_COMPILATION. `MEZZE_TRACE_INLINING=1` on its own set its
        // engine options correctly and then had its output swallowed by the
        // level=OFF below, so the flag looked like a no-op and the option name
        // looked wrong. That cost a detour; the inlining tree is the instrument
        // W-P1 needed.
        fun flagOn(name: String): Boolean = System.getenv(name)?.let {
            it == "1" || it.equals("true", ignoreCase = true)
        } ?: false
        val traceRequested = flagOn("MEZZE_TRACE_COMPILATION") ||
            flagOn("MEZZE_TRACE_INLINING") ||
            flagOn("MEZZE_TRACE_TTI")
        if (!traceRequested) {
            System.setProperty("polyglot.log.level", "OFF")
        }

        // Truffle JIT is ON by default for standalone apps (truffle-runtime
        // is on the classpath; engine.Compilation defaults to true). Users
        // can disable with MEZZE_JIT=0 if a startup-sensitive workload
        // prefers interpreter-only.
        val jitRequestedOff = System.getenv("MEZZE_JIT")?.let {
            it == "0" || it.equals("false", ignoreCase = true)
        } ?: false
        // Detect whether we're running on the JIT-capable Truffle runtime
        // (HotSpotTruffleRuntime) or the interpreter-only fallback
        // (DefaultTruffleRuntime — used in native-image builds where Graal
        // partial evaluation isn't available). On the latter,
        // `engine.Compilation` is not a recognized option and trying to
        // set it throws "Could not find option with name engine.Compilation"
        // before we even start running user code. Treat MEZZE_JIT=0 as a
        // no-op there with a warning: JIT was never available anyway, so
        // there's nothing to switch off. (#195)
        val jitCapable = try {
            val rt = com.oracle.truffle.api.Truffle.getRuntime()
            // DefaultTruffleRuntime is the pure-interpreter fallback;
            // anything else (HotSpotTruffleRuntime in JVM mode) is JIT-capable.
            !rt.javaClass.name.endsWith("DefaultTruffleRuntime")
        } catch (_: Throwable) { true }
        val jitDisabled = jitRequestedOff && jitCapable
        if (jitRequestedOff && !jitCapable) {
            System.err.println(
                "[mezze] MEZZE_JIT=0 ignored — this binary is interpreter-only " +
                "(no Truffle JIT available). No-op."
            )
        }
        // MEZZE_TRACE_COMPILATION=1 surfaces Truffle's "function X
        // compiled" log lines — the cleanest yes/no for whether JIT
        // is actually running in this binary.
        val traceCompilation = System.getenv("MEZZE_TRACE_COMPILATION")?.let {
            it == "1" || it.equals("true", ignoreCase = true)
        } ?: false
        val traceRequestedOnButNotCapable = traceCompilation && !jitCapable
        if (traceRequestedOnButNotCapable) {
            System.err.println(
                "[mezze] MEZZE_TRACE_COMPILATION=1 ignored — this binary is " +
                "interpreter-only (no compilation events to trace). No-op."
            )
        }
        // MEZZE_TRACE_INLINING=1 → the INLINING TREE (engine.TraceInlining),
        // plus the per-compilation summary (engine.TraceCompilationDetails).
        //
        // It used to set only the summary, which gives `Inlined 8Y 0N` — a
        // COUNT. A count tells you whether anything was refused; it cannot tell
        // you WHICH call site, at what depth, or why, and when nothing is
        // refused it says nothing at all. W-P1 is the cautionary tale: all three
        // of its programs reach `9Y 0N`, so the summary declared them
        // equivalent while one ran 2.1x slower.
        val traceInlining = System.getenv("MEZZE_TRACE_INLINING")?.let {
            it == "1" || it.equals("true", ignoreCase = true)
        } ?: false
        // MEZZE_OSR_THRESHOLD=<int> → override engine.OSRCompilationThreshold.
        // Default is 100,000. Lower to force OSR to fire earlier on
        // tight loops (useful for benching small-N programs where
        // 100k iterations would dwarf the loop body's natural size).
        val osrThreshold = System.getenv("MEZZE_OSR_THRESHOLD")?.toIntOrNull()
        // MEZZE_TRACE_TTI=1 → engine.TraceTransferToInterpreter: prints
        // stack trace at every transferToInterpreter call (deopt diagnostic).
        val traceTTI = System.getenv("MEZZE_TRACE_TTI")?.let {
            it == "1" || it.equals("true", ignoreCase = true)
        } ?: false
        val engineBuilder = Engine.newBuilder()
            .allowExperimentalOptions(true)
            .option("engine.WarnInterpreterOnly", "false")
            // Multi-tier compilation stays ON (Truffle's default). It was switched off on
            // 2026-11-18 for BUG 76 (a propagation yield mis-executing under first-tier code);
            // the carrier machine made that design moot a day later, and the switch was kept
            // on the strength of the PARK kernels alone. Measured 2026-11-21 against main on
            // the fast path: last-tier-only made a pure `seq::fold` 2.3–3.5x slower and the
            // HTTP work route 18.5% slower; with multi-tier back both are at parity.
            .apply { if (jitDisabled) option("engine.Compilation", "false") }
            .apply { if (traceCompilation && jitCapable) option("engine.TraceCompilation", "true") }
            .apply {
                if (traceInlining && jitCapable) {
                    // TraceInlining prints NOTHING on its own — the tree is
                    // emitted as part of a compilation's trace, so the base
                    // TraceCompilation has to be on too. Setting just the two
                    // detail options gave an empty log and looked like the
                    // option name was wrong.
                    option("engine.TraceCompilation", "true")
                    option("engine.TraceCompilationDetails", "true")
                    option("engine.TraceInlining", "true")
                }
            }
            .apply { if (traceTTI && jitCapable) option("engine.TraceTransferToInterpreter", "true") }
            // Aggressive compilation thresholds. Mezze's static type system
            // means call-site types stabilize at invocation #1, so the JIT's
            // profiling data is good enough at low iteration counts. Defaults
            // (~64 Tier 1, ~10000 Tier 2) waste hundreds of milliseconds in
            // unoptimized code. Measured on fib(35)+fib(38): ~8% wall-time
            // reduction with these settings.
            // THE NOTE THIS REPLACES SAID: "boxingEliminationTypes = {}
            // (disabled) — with boxing elimination ON, these low thresholds
            // cause a deopt storm. If boxing elimination is re-enabled, raise to
            // 200/1000/500." Both halves are now out of date.
            //
            // Boxing elimination IS on — `MezzeBytecodeRootNode` reads
            // `boxingEliminationTypes = {long, double, boolean}` — and the
            // instruction to raise these was then TESTED and declined.
            // `MEZZE_ENGINE_OPTS` makes it a no-rebuild A/B, and on
            // `mezze-benchmark`'s mandelbrot at `--scale 3` the raised set is not
            // a win: INTERLEAVED pairs (current, raised, current, raised …, so
            // that drift cannot favour one) came out 27.3/32.6, 14.4/38.0,
            // 16.2/37.7 and 33.3/27.1 — three of four for the thresholds as they
            // are. A block of five runs taken BEFORE interleaving read 34.0 then
            // 25.9 for the raised set and looked like a 1.31x win; the same
            // settings then produced a descending 32.8, 29.3, 25.4, 17.7, 16.7,
            // which is the machine warming up, not the setting.
            //
            // So: no deopt storm materialised, and these stay. Anyone revisiting
            // it should interleave, and should know that mezze's figure on that
            // kernel spans 8.8-31.3 ns/unit at `--scale 3` while kotlin's holds
            // to ±1% — the spread is JIT warmup inside a one-second window, and
            // it only settles at `--scale 6` (24.6-26.8, ±4%).
            .apply {
                if (jitCapable && !jitDisabled) {
                    option("engine.FirstTierCompilationThreshold", "16")
                    option("engine.LastTierCompilationThreshold", "100")
                    option("engine.SingleTierCompilationThreshold", "32")
                    // OSR (on-stack replacement) threshold: how many loop
                    // iterations before the JIT compiles a running loop.
                    // Default is 100K — too high for FP-style one-shot loops
                    // (e.g. range(0, 10M).fold). 10K gives 10× faster warmup
                    // for loops entered once. MEZZE_OSR_THRESHOLD overrides.
                    option("engine.OSRCompilationThreshold",
                        (osrThreshold ?: 10_000).toString())
                    // Increase recursion inlining depth from the default (2)
                    // to 4. Measured on fib(40) native: 680ms → 530ms (~22%).
                    // The extra depth lets PE inline 2 levels of recursive
                    // calls, enabling escape analysis to scalar-replace the
                    // Long boxing + Object[] varargs at DirectCallNode.call().
                    // No measurable impact on startup or non-recursive
                    // benchmarks (seq fusion, noop).
                    option("compiler.InliningRecursionDepth", "4")
                }
            }
            // The app's own engine options, in the precedence `mez dev` uses:
            // Mezze.toml `engine = { … }` (baked at build time), then the
            // run-time MEZZE_ENGINE_OPTS, then `--engine-opt` (baked). Each
            // layer OVERRIDES the defaults above and the layers below it.
            .apply { for ((k, v) in EmbeddedApp.engineOptions) option(k, v) }
            // MEZZE_ENGINE_OPTS="key1=val1,key2=val2" → pass arbitrary engine
            // options through to Truffle. For perf experimentation without
            // recompiling (e.g. "engine.Inlining=false,engine.SingleTierCompilationThreshold=50000").
            .apply {
                System.getenv("MEZZE_ENGINE_OPTS")?.takeIf { it.isNotBlank() }?.let { raw ->
                    for (pair in raw.split(",")) {
                        val eq = pair.indexOf('=')
                        if (eq > 0) {
                            val k = pair.substring(0, eq).trim()
                            val v = pair.substring(eq + 1).trim()
                            try { option(k, v) } catch (e: Exception) {
                                System.err.println("[mezze] MEZZE_ENGINE_OPTS: ignoring '$k=$v' — ${e.message}")
                            }
                        }
                    }
                }
            }
            .apply { for ((k, v) in EmbeddedApp.engineOverrides) option(k, v) }
            // Polyglot routes engine.Trace* output through its own logger. Pin
            // it to stderr so users see the trace events without needing
            // --log.file=...; safe always since options are off by default.
            .apply { if ((traceCompilation || traceInlining || traceTTI) && jitCapable) err(System.err) }

        val profile = args.contains("--profile")
        val coverage = args.contains("--coverage")
        val allocations = args.contains("--allocations")
        val inspect = args.contains("--inspect")
        val inspectBrk = args.contains("--inspect-brk")
        // `--dap` / `--dap=<port>`: start GraalVM's Debug Adapter Protocol server
        // so VS Code (or any DAP client) can attach for breakpoints/stepping.
        // Defaults to port 4711 (the DAP tool's default). `--dap-brk` suspends on
        // entry so the client can set breakpoints before anything runs.
        val dap = args.contains("--dap") || args.any { it.startsWith("--dap=") } || args.contains("--dap-brk")
        val dapBrk = args.contains("--dap-brk")
        val dapPort = args.firstNotNullOfOrNull { a ->
            if (a.startsWith("--dap=")) a.substringAfter("=").toIntOrNull() else null
        } ?: 4711
        val insightFile = args.firstNotNullOfOrNull { a ->
            if (a.startsWith("--insight=")) a.substringAfter("=") else null
        }

        // User-app native binaries don't ship the Truffle instrumentation
        // tool jars (cpusampler, coverage, chromeinspector, insight) — they
        // were dropped from the classpath in NativeBuildPath.extractRuntimeClasspath
        // to keep the binary slim. The options they expose simply don't
        // exist at runtime, and enabling one causes engineBuilder.build()
        // to throw "Could not find option with name cpusampler" before user
        // code runs. Same root cause as #195 (MEZZE_JIT=0 on DefaultTruffleRuntime).
        //
        // Historical note: earlier attempts (#236) gated on `!jitCapable`
        // to demote these flags. That was correct while user native binaries
        // used the interpreter-only DefaultTruffleRuntime. Once #402 turned
        // on --macro:truffle-svm, native binaries became jitCapable=true —
        // so the guard let the option calls through and the crash returned.
        //
        // Fix: probe the option registry ONCE against a throwaway engine
        // (Engine.getOptions() enumerates every option every registered tool
        // exposes). Each flag checks if its option key is present before
        // touching engineBuilder — if the tool jar isn't shipped, the option
        // isn't registered, so we skip setting it and print a warning.
        // Building the probe engine is unavoidable overhead but only pays
        // when the user asked for instrumentation, and it's cheap (<50ms).
        // Only build the probe engine when the user actually requested
        // instrumentation — the probe engine's creation initializes
        // process-global Truffle options to their defaults, which steals
        // options like engine.TraceTransferToInterpreter and prevents the
        // real engine from setting them. (#515, deopt-trace fix)
        val instrumentationRequested = profile || coverage || allocations ||
            inspect || inspectBrk || dap || insightFile != null
        val availableOptions: Set<String> = if (!instrumentationRequested) {
            emptySet()
        } else try {
            Engine.newBuilder().option("engine.WarnInterpreterOnly", "false").build().use { probe ->
                probe.options.mapNotNull { it.name }.toSet()
            }
        } catch (_: Throwable) {
            emptySet()
        }

        fun trySetOption(flagName: String, primaryOption: String, action: () -> Unit): Boolean {
            if (primaryOption !in availableOptions) {
                System.err.println(
                    "[mezze] $flagName ignored — this binary doesn't ship the required Truffle tool " +
                    "(option '$primaryOption' not registered). " +
                    "Run via `mez exec` / `mez dev` for full tooling."
                )
                return false
            }
            return try {
                action()
                true
            } catch (e: IllegalArgumentException) {
                System.err.println("[mezze] $flagName ignored — ${e.message?.trim() ?: "option not registered"}")
                false
            }
        }

        if (profile) {
            val out = File(outputDir(), "mezze-profile.txt")
            out.parentFile?.mkdirs()
            val ok = trySetOption("--profile", "cpusampler") {
                engineBuilder.option("cpusampler", "true")
                    .option("cpusampler.OutputFile", out.absolutePath)
            }
            if (ok) System.err.println("[mezze] profile → ${out.absolutePath}")
        }
        if (coverage) {
            val out = File(outputDir(), "mezze-coverage.txt")
            out.parentFile?.mkdirs()
            val ok = trySetOption("--coverage", "coverage") {
                engineBuilder.option("coverage", "true")
                    .option("coverage.OutputFile", out.absolutePath)
            }
            if (ok) System.err.println("[mezze] coverage → ${out.absolutePath}")
        }
        if (allocations) {
            val out = File(outputDir(), "mezze-allocations.txt")
            out.parentFile?.mkdirs()
            val ok = trySetOption("--allocations", "mezze-allocations") {
                engineBuilder.option("mezze-allocations", "true")
                    .out(PrintStream(out.outputStream(), true))
            }
            if (ok) System.err.println("[mezze] allocations → ${out.absolutePath}")
        }
        if (insightFile != null) {
            val f = File(insightFile)
            if (!f.exists()) {
                System.err.println("Error: --insight=$insightFile: file not found")
                kotlin.system.exitProcess(1)
            }
            trySetOption("--insight", "insight") { engineBuilder.option("insight", f.absolutePath) }
        }
        if (inspect || inspectBrk) {
            val ok = trySetOption("--inspect", "inspect") {
                engineBuilder.option("inspect", "4242")
                if (inspectBrk) engineBuilder.option("inspect.Suspend", "true")
                // #356 — BDSL bytecode has no debugger instrumentation; force off
                // so scopes/breakpoints/stepping keep working on the AST path.
                com.mezze.interpreter.runtime.MezzeLanguage.enableBdslDebugInstrumentation()
            }
            if (ok) System.err.println("[mezze] devtools listening on chrome://inspect — port 4242")
        }
        if (dap) {
            val ok = trySetOption("--dap", "dap") {
                // GraalVM's built-in DAP server (dap-tool). Statement/root source
                // sections + StatementTag on the Truffle nodes make Mezze line
                // breakpoints + stepping work through it.
                engineBuilder.option("dap", dapPort.toString())
                if (dapBrk) engineBuilder.option("dap.Suspend", "true")
                else engineBuilder.option("dap.Suspend", "false")
                // #356 — BDSL bytecode has no debugger instrumentation; force off
                // so scopes/breakpoints/stepping keep working on the AST path.
                com.mezze.interpreter.runtime.MezzeLanguage.enableBdslDebugInstrumentation()
            }
            if (ok) System.err.println("[mezze] DAP server listening on port $dapPort — attach a DAP client (VS Code)")
        }

        val engine = engineBuilder.build()
        // Three states: JIT capable + requested on, JIT capable + requested off,
        // JIT unavailable (native).
        val jitState = when {
            !jitCapable -> "N/A (interpreter-only runtime)"
            jitDisabled -> "OFF (MEZZE_JIT=0)"
            else -> "ON"
        }
        mark("Engine built (JIT $jitState)")
        return engine
    }

    private fun executeWithTruffle(
        program: com.mezze.interpreter.runtime.ClosedProgram,
        performers: List<Array<String>> = emptyList(),
        // Entry-point identity: entry function content-hash hex (never a name).
        entryHash: String? = null,
        args: List<String> = emptyList(),
        timing: Boolean = false,
        t0: Long = System.nanoTime(),
        engineAhead: java.util.concurrent.Future<Engine>? = null,
    ) {
        fun mark(label: String) {
            if (timing) System.err.println("[${(System.nanoTime() - t0) / 1_000_000}ms] $label")
        }
        val engine = joinEngine(engineAhead ?: startEngine(args, timing, t0))
        mark("engine joined")
        // Ground truth for "does this binary JIT?".
        //   HotSpotTruffleRuntime → JIT via Graal partial evaluation
        //   DefaultTruffleRuntime → pure interpreter
        if (System.getenv("MEZZE_DIAG") == "1") {
            val runtime = com.oracle.truffle.api.Truffle.getRuntime()
            System.err.println("[mezze] Truffle runtime: ${runtime.javaClass.name} (${runtime.name})")
        }

        // Polyglot: enable a guest language iff the project's Mezze.toml
        // declares its `[polyglot.<lang>]` section (or a sidecar next to
        // a shipped binary contributes it) AND the language's Truffle
        // provider is actually installed on this engine's classpath.
        // Bare `mez` bundles ONLY :interpreter's Mezze provider — the
        // Python/JS/Wasm engines arrive via user-installed provider
        // packages (`mezze-python`, `mezze-js`, `mezze-wasm`) whose
        // `[jars]` tables are placed on the wire child's classpath by
        // `mez sync`. Every allowlist entry we hand `Context.newBuilder`
        // must map to a language `engine.getLanguages()` knows about,
        // otherwise the builder throws at build() time. Filtering here
        // keeps a stray `[polyglot.python]` in a bare-`mez` project a
        // recoverable warning rather than a hard boot failure.
        // The artifact the sidecars sit beside: the app's jar when this runs from
        // one (`java -cp <app>.jar …`), else the native binary itself.
        val selfExe = appJar() ?: try { resolveSelfExe() } catch (_: Throwable) { null }
        val polyglot = com.mezze.interpreter.polyglot.PolyglotManifest
            .loadForBinary(File("."), selfExe)

        // Which languages, with which options, is DECLARED — by the project's
        // `[polyglot.<id>]` tables (or the binary's sidecars) and by each
        // language's provider package. mez names no language here.
        val polyglotRoot = com.mezze.interpreter.polyglot.PolyglotManifest.discover(File("."))?.parentFile ?: File(".")
        val setup = com.mezze.interpreter.polyglot.PolyglotManifest
            .guestSetup(polyglot, polyglotRoot, engine.languages.keys)
        val extraLanguages = setup.languages
        for (missing in setup.missing) {
            System.err.println(
                "[mezze] [polyglot.$missing] declared but no provider on the " +
                "classpath — add the package that provides '$missing' to [dependencies] " +
                "(see `docs/polyglot/packages.md`) and rerun `mez sync`."
            )
        }
        val languageIds = (listOf(MezzeLanguage.ID) + extraLanguages).toTypedArray()
        val contextBuilder = Context.newBuilder(*languageIds)
            .engine(engine)
            .allowAllAccess(true)
            .allowCreateThread(true)
        // The guest options are built ONCE, then applied to the ambient Context
        // AND handed to MezzePolyglotSupport so the per-thread inner Contexts get
        // the same options (A4 — newInnerContextBuilder does not inherit them).
        val guestOptions = setup.options
        if (guestOptions.isNotEmpty()) {
            contextBuilder.allowExperimentalOptions(true)
            for ((_, opts) in guestOptions) for ((k, v) in opts) contextBuilder.option(k, v)
            com.mezze.interpreter.runtime.MezzePolyglotSupport.setGuestLanguageOptions(guestOptions)
        }
        com.mezze.interpreter.runtime.MezzePolyglotSupport.setEvalWrappers(
            setup.evalWrappers.mapValues { (_, w) -> arrayOf(w.wrap, w.result) })
        com.mezze.interpreter.runtime.MezzePolyglotSupport.setSharedContextLanguages(setup.sharedContext)
        val context = contextBuilder.build()
        mark("Context built")

        // A4 (async + polyglot): deliberately do NOT warm js/python in this
        // ambient Context. GraalJS/GraalPython are single-threaded, and a
        // Context that has initialized a single-threaded language becomes
        // single-threaded AS A WHOLE — so a single no-op js eval here would
        // pin the ambient Context to this thread and mezze's own async
        // virtual threads could no longer enter it (the "not allowed for
        // language(s) js" crash). Instead each thread runs guest code in its
        // OWN inner Context, created lazily on first use (PolyglotNatives
        // .threadContextId), so the ambient Context stays multi-threaded for
        // mezze and every guest access is single-threaded within its own
        // context. See warmupPolyglotLanguages for why it is now a no-op.
        warmupPolyglotLanguages(context, extraLanguages)

        try {
            val projectRoot = java.nio.file.Paths.get(".")
            // process_args returns what the user passed to the binary, not
            // what the JVM/native launcher saw. Strip our instrumentation
            // flags first — they're mez surface, not user-program input.
            val mezzeFlags = setOf("--profile", "--coverage", "--allocations",
                "--inspect", "--inspect-brk", "--debug", "--help", "-h")
            val userArgv = args.filter { a ->
                a !in mezzeFlags && !a.startsWith("--insight=")
            }.toTypedArray()
            com.mezze.interpreter.nodes.builtin.effects.EnvironmentNatives
                .setWireArgv(userArgv)

            MezzeLanguage.setProgramForDirectExecution(program, performers, projectRoot, entryHash)
            mark("program handed to MezzeLanguage")

            val source = Source.newBuilder(
                MezzeLanguage.ID,
                "# Standalone execution",
                "__standalone__.mz"
            ).buildLiteral()
            mark("source built — calling context.eval()")

            // AppCDS training mode: by this point Engine + Context + language
            // are loaded and all Truffle/Polyglot infrastructure classes have
            // been touched. Skip the actual user-code eval so we can capture
            // a class-data-sharing archive without executing main(). The
            // build pipeline runs the jar once with this flag set, captures
            // the .jsa, then the launcher uses it on real runs to shave
            // ~50% off cold start. (#215)
            if (System.getenv("MEZZE_CDS_DRYRUN") == "1") {
                // Force-load runtime classes so they land in the CDS
                // archive. Without this, first use pays ~50ms of class
                // loading (BytecodeCompiler ~20ms + MezzeRecord/Function
                // ~30ms). CDS pre-verification drops those to ~5ms.
                // We DON'T run context.eval() — that would execute user
                // code with potential side effects (I/O, network, etc.).
                try {
                    // BDSL bytecode compiler and generated root node
                    Class.forName("com.mezze.interpreter.bytecode.BytecodeCompiler")
                    Class.forName("com.mezze.interpreter.bytecode.MezzeBytecodeRootNodeGen")
                    // Core value types used by performer record construction
                    Class.forName("com.mezze.interpreter.values.MezzeRecord")
                    Class.forName("com.mezze.interpreter.values.MezzeRecord\$Shape")
                    Class.forName("com.mezze.interpreter.values.MezzeRecord\$FieldLocation")
                    Class.forName("com.mezze.interpreter.values.MezzeFunction")
                    Class.forName("com.mezze.interpreter.runtime.MezzeContext")
                    // Stdlib runtime data (CBOR snapshot of pre-lowered functions)
                    Class.forName("com.mezze.language.stdlib.StdlibRuntimeData")
                } catch (_: Throwable) {}
                mark("CDS_DRYRUN — runtime classes warmed for archive")
                return
            }

            context.eval(source)
            mark("context.eval() returned")
            if (System.getenv("MEZZE_STARTUP_STATS") == "1") printStartupStats(program)
        } finally {
            context.close(true)
            mark("context closed")
        }
    }

    /**
     * What the run did, as counts (MEZZE_STARTUP_STATS=1) — the start-up guard
     * (StartupWorkGuardTest) bounds these, not milliseconds: functions decoded,
     * native groups and DSL declaration files loaded, stdlib snapshot sections
     * read, classes loaded.
     */
    private fun printStartupStats(program: com.mezze.interpreter.runtime.ClosedProgram) {
        val classes = java.lang.management.ManagementFactory.getClassLoadingMXBean().totalLoadedClassCount
        System.err.println(
            "startup-stats functions=${program.size} decoded=${program.decodedCount()}" +
                " nativeGroups=${com.mezze.interpreter.nodes.builtin.NativeDispatch.loadedGroupCount()}" +
                " dslFiles=${com.mezze.interpreter.nodes.builtin.dsl.NativeBootstrap.loadedFileCount()}" +
                " stdlibSections=${com.mezze.language.stdlib.SnapshotContainer.decodeLog().values.sum()}" +
                " classes=$classes"
        )
    }

    /**
     * No-op under the A4 per-thread-inner-Context model (kept as a seam).
     *
     * This used to eval a no-op snippet (`1`) in each single-threaded guest
     * (js/python) in the AMBIENT Context, to pin this thread as the owner so
     * later evals didn't bounce. That is exactly the wrong thing now: once a
     * single-threaded language is initialized in the ambient Context, the whole
     * Context is single-threaded, so mezze's async virtual threads can't enter
     * it. Guest languages are instead initialized lazily, each in its own
     * per-thread inner Context (PolyglotNatives.threadContextId), so there is
     * nothing to pin here and warming the ambient Context must be avoided.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun warmupPolyglotLanguages(context: Context, languages: List<String>) {
        // Intentionally empty — see the doc comment.
    }
}
