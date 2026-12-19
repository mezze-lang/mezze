package com.mezze.language.cli.commands

import com.mezze.language.truffleir.firstNamed
import com.mezze.language.truffleir.functionHashes
import com.akuleshov7.ktoml.Toml
import com.mezze.language.cli.`package`.MezzeToml
import com.mezze.language.codebase.SQLiteMezzeStore
import com.mezze.language.codebase.StorePopulator
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.StoreSerialization
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.langservice.printing.ErrorFormatter
import com.mezze.language.langservice.printing.ParseErrorFormatter
import com.mezze.language.ast.*
import com.mezze.language.typedast.TypedLetDecl
import java.io.File
import java.security.MessageDigest

/**
 * Handle `mez build` — compile project and produce artifacts.
 *
 * Flow:
 * 1. Read Mezze.toml → find app entry file
 * 2. Open .mez/store/src.sqlite, compile (same as mez dev)
 * 3. Scatter results into store
 * 4. Compute transitive closure from entry hash
 * 5. Create minimal blobs.sqlite with only reachable IR
 * 6. Package into JAR (future: full fat JAR with Truffle runtime)
 */
class BuildCommand {

    fun execute(args: List<String>, invocationDir: File = File(System.getProperty("user.dir"))) {
        val msg = CliMessages()
        // Resolve the project root by walking up to the nearest Mezze.toml, so
        // `mez build` works from any subdirectory and writes .build/ + .mez/ at the
        // root (see ProjectRoot). `currentDir` is the root everywhere below.
        val currentDir = ProjectRoot.discover(invocationDir) ?: invocationDir
        val mezzeToml = File(currentDir, "Mezze.toml")

        if (!mezzeToml.exists()) {
            System.err.println(msg.noManifest())
            return
        }

        // The validated configuration (main resolved it up front; a direct call
        // resolves it here) — BEFORE the decode, so a missing or malformed key is
        // reported with its line, all problems at once, never as a decode error.
        val config = com.mezze.language.cli.config.ActiveConfig.forProject(currentDir, args)

        val manifest = try {
            Toml.decodeFromString(MezzeToml.serializer(), mezzeToml.readText())
        } catch (e: Exception) {
            System.err.println(msg.badManifest(e.message))
            return
        }

        if (manifest.app == null || manifest.app.isEmpty()) {
            System.err.println(msg.noApp(manifest.`package`.name))
            return
        }
        val appName = args.find { it.startsWith("--app=") }?.substringAfter("=")
            ?: args.indexOf("--app").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
                ?.takeIf { !it.startsWith("-") }

        // `--native` / `-n` produces a standalone executable next to the JAR.
        //
        // Which native build — `--native=<build>`, else MEZZE_NATIVE_BUILD, else
        // the app's `native.build`, else quick (config.NativeBuild):
        //   quick: the toolchain's prebuilt, app-less shell binary (the whole
        //       runtime, JIT included) with the app's IR appended as a footer.
        //       A copy and an append: seconds, and no native-image unless the
        //       toolchain has no shell for this language set yet.
        //   full: native-image builds a runtime for this app (~77 s), the IR
        //       baked into the image heap. `native.options` are appended to its
        //       native-image command.
        // Both run at the same speed, and both skip the work when the binary on
        // disk is already up to date.
        val nativeBuild = args.contains("--native") || args.contains("-n")

        if (nativeBuild) NativeBuildPath.removeLegacyProjectCaches(currentDir)

        val effectiveApp = (if (appName != null) config.app(appName) else config.apps.firstOrNull())
        val appConfig = if (appName != null) {
            manifest.app.find { it.name == appName } ?: run {
                System.err.println(msg.appNotFound(appName, manifest.app.map { it.name }))
                return
            }
        } else {
            manifest.app.first()
        }
        // The resolver returns no app only for an invalid one, and it threw for that.
        checkNotNull(effectiveApp) { "validated config has no app '${appConfig.name}'" }
        val fullBuild = effectiveApp.nativeBuild.value == com.mezze.language.cli.config.NativeBuild.FULL

        // Output directory: --out-dir > MEZZE_OUT_DIR > [paths] out > .build
        // (resolved and validated by the config layer; always absolute).
        val outRootDir = config.paths.out.value

        val appFile = File(currentDir, appConfig.path)
        if (!appFile.exists()) {
            System.err.println(msg.appFileNotFound(appFile))
            return
        }

        // Nothing to do: every input of the last build is what it was, and every
        // artifact it wrote is still the one it wrote (BuildStamp). Decided before
        // anything else is resolved — probing the JDK alone runs `java -version`
        // per candidate, most of a no-op build. A stamp is only ever written by a
        // build those checks passed under the same JDKs (BuildStamp.options).
        val buildStarted = System.nanoTime()
        val timing = System.getenv("MEZZE_TIMING") != null
        val manifestText = mezzeToml.readText()
        // When this build began looking at its sources: a source written after it
        // is not vouched for by its file times next time (BuildInputs).
        val began = CheckReplay.now()
        // The configuration the artifacts were written under is part of what they are: the launcher holds
        // the app's jvm options, the jar its engine options, a native build its options, and flags and
        // env vars reach those too — while only Mezze.toml is among the build's input files.
        val configured = listOf(
            "jvm=" + effectiveApp.jvm.joinToString("\u0002") { it.value },
            "native=" + effectiveApp.nativeBuild.value.word + "\u0002" + effectiveApp.nativeOptions.joinToString("\u0002") { it.value },
            "engine=" + effectiveApp.engineEntries.joinToString("\u0002") { (k, v) -> "$k=${v.value}@${v.source.javaClass.simpleName}" },
            "out=" + config.paths.out.value.path,
        )
        val buildOptions = BuildStamp.options(args + configured, findRuntimeJar())
        // A BUILT APP IS A CLOSED WORLD: the only way in from outside is the entry declared
        // in Mezze.toml. Said before the cache inputs are computed, since it is one of them
        // (LoweringFlags.CLOSED_WORLD_ROOTS) — it lets a top-level function's record
        // parameter be split into scalars, which no open-world producer may do.
        com.mezze.language.typechecker.compiler.LoweringFlags.closedWorldRoots = appConfig.entry
        val inputsNow = BuildInputs.unchanged(currentDir, appConfig.name, manifestText)
        if (inputsNow != null) {
            BuildStamp.upToDate(currentDir, appConfig.name, inputsNow.inputs, buildOptions)?.let { artifacts ->
                if (timing) System.err.println("[${(System.nanoTime() - buildStarted) / 1_000_000}ms] build up to date")
                printSummary(currentDir, appConfig.name, artifacts, (System.nanoTime() - buildStarted) / 1_000_000, 0)
                return
            }
        }
        // A build that dies half way must leave nothing vouching for what it half wrote.
        BuildStamp.forget(currentDir, appConfig.name)

        // Resolve the JDK/GraalVM up front. A jar build runs on any JDK 21+
        // (interpreter if not GraalVM — warn, don't block). A native build is
        // the ONE path that cannot degrade: it needs a matching-line GraalVM
        // with native-image, so it hard-fails cleanly here instead of letting
        // native-image die deep in the build with a cryptic trace.
        val resolved = com.mezze.language.typechecker.PhaseTiming.phase(null, "pre-jdk") { com.mezze.language.cli.GraalvmResolver.resolve() }
        if (!resolved.canRun) {
            throw com.mezze.language.cli.MezzeCliError(
                resolved.degradeReason ?: "no usable JDK found",
                hint = "install GraalVM ${com.mezze.language.cli.BuildInfo.GRAAL_LINE} (see `mez doctor`), " +
                    "or set MEZZE_GRAALVM_HOME",
            )
        }
        // Resolve polyglot config + language jars once, up front. Used for the
        // jar launcher's -cp (jar builds ship these too) AND to key the quick build's shell
        // (a project's shell must match its languages/versions), so the "do we
        // need native-image?" decision depends on whether a shell for THIS
        // capability set already exists.
        val polyglot = com.mezze.language.typechecker.PhaseTiming.phase(null, "pre-polyglot") { com.mezze.language.cli.`package`.PolyglotResolver.resolve(currentDir) }
        val resolvedJarsReport = com.mezze.language.cli.`package`.ResolvedJarsClasspath
            .collect(currentDir).also { r -> r.warnings.forEach { System.err.println("[mez] $it") } }
        // A pinned dependency missing from the cache would build a jar/binary
        // with a silently incomplete classpath — fail loud and point at sync.
        resolvedJarsReport.missingSyncMessage()?.let { msg ->
            throw com.mezze.language.cli.MezzeCliError(msg.substringBefore('\n'),
                hint = msg.substringAfter('\n', "").trim().ifEmpty { "run `mez sync`" })
        }
        // The resolved jars as ONE merged jar (JarSet) — what `mez dev` runs
        // with and what `mez sync`'s GraalPy ran: a jar build ships it, a native
        // build compiles it in (and keys its shell on it). Empty: no jars.
        val polyglotJars: List<File> = if (resolvedJarsReport.jars.isEmpty()) emptyList() else {
            val runtimeJar = findRuntimeJar() ?: throw com.mezze.language.cli.MezzeCliError(
                "mezze-runtime.jar not found — the dependency jars are packed against it",
                hint = "reinstall mez (`./gradlew :cli:installNative`, or `:cli:installDist` for a dev build)",
            )
            val bundle = try {
                com.mezze.language.cli.`package`.JarSet.ensure(resolvedJarsReport.jars, runtimeJar) { System.err.println("[mez] $it") }
            } catch (e: java.io.IOException) {
                throw com.mezze.language.cli.MezzeCliError(
                    "could not pack the dependency jars into one: ${e.message ?: e.javaClass.simpleName}",
                    hint = "run `mez sync --clean` to re-fetch them",
                )
            }
            listOf(bundle!!.jar)
        }
        // native-image takes the jars as resolved, NOT the merged one: a GraalVM
        // language's jars are Java modules native-image loads by their module
        // descriptors (`ForceOnModulePath`), and one merged jar can hold none of
        // them — with it the build failed: "Module descriptor for the module
        // com.oracle.truffle.truffle_nfi was not found in class-path entry: …/deps.jar".
        val nativeImageJars: List<File> = resolvedJarsReport.jars.map { it.jarPath }

        // A full build always needs native-image; a quick one only when the toolchain has
        // no shell for this language set yet (it is then built once, into the
        // toolchain's home — see NativeBuildPath.ToolchainShell).
        val needsNativeImage = nativeBuild &&
            (fullBuild || NativeBuildPath.ToolchainShell.locate(polyglot, nativeImageJars) == null)
        if (needsNativeImage && !resolved.native) {
            throw com.mezze.language.cli.MezzeCliError(
                "mez build --native needs GraalVM ${com.mezze.language.cli.BuildInfo.GRAAL_LINE} " +
                    "with native-image (have: ${resolved.version ?: "no JDK"})",
                hint = "install a matching GraalVM (see `mez doctor`), set MEZZE_GRAALVM_HOME, " +
                    "or drop --native to build a JVM jar",
            )
        }
        // --require-jit / --require-native: turn a would-be warning into a hard
        // CI failure. (jar builds are fine on a plain JDK unless required.)
        com.mezze.language.cli.GraalvmResolver.requirementFailure(
            resolved,
            requireJit = args.contains("--require-jit"),
            requireNative = args.contains("--require-native"),
        )?.let { throw com.mezze.language.cli.MezzeCliError(it, hint = "see `mez doctor`") }
        // Warn once if degraded (e.g. plain JDK → jar runs without Truffle JIT).
        if (!needsNativeImage) com.mezze.language.cli.GraalvmResolver.warnIfDegraded(resolved)

        // Opens + invalidates any cache a different mez version wrote (the
        // stale-IR-at-runtime guard). Shared with check / exec / dev — see
        // ProjectStore.
        val store = com.mezze.language.typechecker.PhaseTiming.phase(null, "pre-store") { ProjectStore.open(currentDir) }
        // A build writes much and reads little of what it writes: the WAL is checkpointed when the
        // writes pause and at close, not every 4 MB (each checkpoint syncs the file) — as `mez check` does.
        store.deferCheckpoints()
        store.checkpointsInBackground = true
        // Project modules that do not import each other are checked at once, level by level through
        // the import graph, as `mez check` and `mez dev` check them. MEZZE_CHECK_THREADS=1: one at a time.
        com.mezze.language.typechecker.module.ParallelModuleChecker.threads =
            System.getenv("MEZZE_CHECK_THREADS")?.toIntOrNull() ?: Runtime.getRuntime().availableProcessors()
        com.mezze.language.typechecker.PrecompiledStdlib.setStore(store)
        com.mezze.language.typechecker.ModuleResolver.setStore(store)
        // Incremental typecheck reuse: a project module unchanged since the last
        // run is read back, not re-checked (the CheckedModuleCache `mez check`
        // uses — off until a command sets cacheStore). Flushed before close below.
        // CLI-only: the WASM build never runs this, so it never opens SQLite.
        com.mezze.language.typechecker.ModuleResolver.cacheStore = lazyOf(store)
        // What `comptime` blocks see when they ask `std::codebase` about this
        // project: the same store this build indexes into.
        // The fresh compile's write into the store, running beside the packing
        // (see [Persist]); null on a cache hit, which writes nothing.
        var persisting: Persist? = null
        val codebase = com.mezze.language.codebase.CodebaseHostAdapter(
            com.mezze.language.codebase.CodebaseQueries(store),
            // A `comptime` block asking about this codebase sees it as this build
            // indexed it: the write is finished first.
            prepare = { persisting?.join(); ProjectIndex.ensure(store, currentDir) },
        )

        try {
            val startTime = buildStarted
            fun ms() = (System.nanoTime() - startTime) / 1_000_000

            // 1. Compile (or load from cache).
            //
            // Cache fast-path: if .mez/store/src.sqlite already has this app's
            // IRs AND every project file on disk content-matches the
            // cached source-hash, skip parse+typecheck+lower entirely.
            //
            // mez dev populates the cache on every save (the typechecker's
            // parser cache writes through), so the typical workflow
            // (edit → save → mez build) hits this fast-path.
            val source = appFile.readText()
            val sourceHash = sha256(source)
            // Module spelling (`-`→`_`) so a hyphenated package keys its modules
            // the same way consumers import it.
            val modulePath = com.mezze.language.cli.`package`.packageNameToModule(manifest.`package`.name)

            val cached = com.mezze.language.typechecker.PhaseTiming.phase(null, "pre-buildcache") { BuildCache.tryLoad(store, appConfig.name, currentDir, inputsNow) }
            val compiledFunctions: List<FunctionIR>
            val performerRecords: List<Array<String>>
            // typedModule available only on the recompile path. The only
            // downstream consumer is entry-shape validation; that's skipped
            // on cache hits (if the IR was good enough to cache, the shape
            // already passed).
            val typedModuleForValidation: com.mezze.language.typedast.TypedModule?
            var metadataForValidation: Map<com.mezze.language.typedast.Hash, com.mezze.language.parsedast.ParsedMetadata> = emptyMap()
            var effectsForValidation: Map<String, com.mezze.language.parsedast.ParsedEffectDecl> = emptyMap()
            var performerEffectsForValidation: Map<String, Set<String>> = emptyMap()
            var warningCount = 0

            if (cached != null) {
                compiledFunctions = cached.functions
                performerRecords = cached.performerRecords
                typedModuleForValidation = null
                if (timing) System.err.println("[${ms()}ms] cache hit (${cached.functions.size} fns) — skipping typecheck")
            } else {
                // A jar build keeps its final IR and reuses the last build's (FinalPrograms).
                com.mezze.language.typechecker.compiler.FinalPrograms.wanted = !nativeBuild
                com.mezze.language.typechecker.compiler.FinalPrograms.prefetchElements = !nativeBuild
                // What the last build kept of this app's final IR, read beside checking: lowering asks for it
                // by the entry's source name (its module's path), which the build knows now.
                if (!nativeBuild) com.mezze.language.typechecker.compiler.FinalPrograms.readAhead(
                    store, com.mezze.language.parsedast.SourcePaths.name(appFile.toPath(), currentDir.toPath())) {
                    CheckReplay.sources(currentDir).map { com.mezze.language.parsedast.SourcePaths.name(it.toPath(), currentDir.toPath()) }
                }
                com.mezze.language.typechecker.compiler.FinalPrograms.last = null
                val compiled = compileFromSource(
                    store = store,
                    source = source,
                    sourceHash = sourceHash,
                    appFile = appFile,
                    appName = appConfig.name,
                    entryName = appConfig.entry,
                    modulePath = modulePath,
                    currentDir = currentDir,
                    timing = timing,
                    ms = ::ms,
                )
                compiledFunctions = compiled.loweredFunctions
                performerRecords = compiled.performerRecords
                typedModuleForValidation = compiled.typedModule
                // Stamp the configuration this IR was produced under, so a later
                // build with a different one misses instead of reusing it.
                BuildCache.recordLoweringConfig(currentDir)
                metadataForValidation = compiled.metadataByHash
                effectsForValidation = compiled.allEffects
                performerEffectsForValidation = compiled.performerEffects
                warningCount = compiled.warningCount
                persisting = Persist.start(compiled.persist)
            }

            // Fold every `comptime` block HERE, before anything is packed.
            //
            // The runtime reduces too, and for `mez dev` / `mez exec` that is
            // where it has to happen. A built artifact is different: it is run
            // many times, so reducing at start-up would make "compile time" mean
            // "every launch" — the work repeated on each run, and an effectful
            // block re-reading the world each time instead of being baked in.
            // Doing it here is what makes the jar and the native image ship a
            // constant. The runtime's pass then finds no sites and does nothing.
            //
            // Reduction rewrites bodies but keeps each function's hash, the same
            // convention MutEraser and TrivialWrapperInliner follow, so
            // everything already persisted by hash stays valid.
            // NOTE: comptime is folded LATER, over the reachable closure — see the
            // `reduceComptime` call below. Folding here would cover user code only.
            // INLINE TRIVIAL WRAPPERS IN USER CODE TOO.
            //
            // This pass had exactly ONE caller — `StdlibPrecompiler` — so a
            // user's own small functions were never inlined, at any optimisation
            // level, ever. Proven rather than read: with the pass as it was,
            // `coresurface` kernel 6 measured 674 ps with it enabled and 663 ps
            // with `MEZZE_INLINE_WRAPPERS=0`, i.e. identical, and
            // `MEZZE_TRACE_WRAPPER=1` printed ZERO decline lines for a user
            // program — `wrapperReason` was never called on a single user
            // function. The stdlib got the win in 2025 and user code never did.
            //
            // `plain = { x } -> x + 1` passes every eligibility rule already:
            // no captures, no locals, countable param reads, no self-call, size
            // well under the 32-node budget. Nothing had to be relaxed; the pass
            // simply was not run.
            //
            // `externalWrappers` is left empty on purpose: user calls INTO the
            // stdlib reach functions the snapshot already inlined, and pulling
            // their bodies across that boundary is a separate change with its own
            // size and cache questions. This covers user-to-user calls only.
            //
            // Hashes are preserved by the pass — the same convention `MutEraser`
            // follows — so `firstNamed(...)` below and everything already
            // persisted by hash stay valid.
            // `MEZZE_USER_INLINE_WRAPPERS=0` disables ONLY this user-code pass.
            // `MEZZE_INLINE_WRAPPERS=0` cannot be used to isolate it, because it
            // is also read by `StdlibPrecompiler` — with that set, `defunc` row 1
            // goes from 788 to 19 791 ps and every row collapses, so it answers
            // nothing about user code.
            val loweredFunctions = if (System.getenv("MEZZE_INLINE_WRAPPERS") == "0"
                    || System.getenv("MEZZE_USER_INLINE_WRAPPERS") == "0") {
                compiledFunctions
            } else {
                val before = compiledFunctions.associateBy { it.hash }
                val after = com.mezze.language.truffleir.TrivialWrapperInliner.inline(before)
                if (System.getenv("MEZZE_TRACE_WRAPPER") != null) {
                    val changed = after.count { (h, f) -> before[h]?.body != f.body }
                    val wrappers = before.values.filter {
                        com.mezze.language.truffleir.TrivialWrapperInliner.isWrapper(it)
                    }
                    var scalarTrue = 0; var scalarFalse = 0
                    val wrapperHashes = wrappers.map { it.hash.hex.take(8) }.toSet()
                    var targetingWrapper = 0
                    for (f in before.values) {
                        val t = f.body.toString()
                        scalarTrue += t.split("isScalarABI=true").size - 1
                        scalarFalse += t.split("isScalarABI=false").size - 1
                        for (w in wrapperHashes) if (t.contains("targetHash=$w")) targetingWrapper++
                    }
                    System.err.println("[wrapper] user pass: ${before.size} fns in, $changed bodies rewritten, " +
                        "${wrappers.size} are wrappers: " + wrappers.take(6).joinToString { it.name ?: "?" })
                    System.err.println("[wrapper] call sites: scalarABI=true $scalarTrue, scalarABI=false $scalarFalse, " +
                        "bodies naming a wrapper hash: $targetingWrapper")
                }
                after.values.toList()
            }

            // Front-door name→hash resolution: the user names their entry in
            // Mezze.toml; we resolve it to a content hash ONCE here and carry
            // the hash (never the name) through persistence / packing /
            // runtime selection. FunctionIR.hash == the entry decl's hash.
            val entryHash = loweredFunctions.firstNamed(appConfig.entry)?.hash
            if (entryHash == null) {
                println(EntryPointCheck.Diagnostic(
                    com.mezze.language.parsedast.diagnostics.ErrorCode.V0512_ENTRY_SIGNATURE,
                    EntryPointCheck.missingEntryMessage(appConfig.entry, loweredFunctions.map { it.name }),
                ).render())
                kotlin.system.exitProcess(4)
            }

            // 2b. Stdlib FunctionIRs are NOT seeded into cache.sqlite.
            //     The old seed loop wrote ~1164 stdlib functions (~4.8 MB)
            //     into every project's cache. Two of the three things that
            //     needed it now resolve elsewhere:
            //
            //       - Build closure walk: NativeBuildPath.computeReachableClosure
            //         resolves stdlib hashes from PrecompiledStdlib in memory.
            //       - BuildCache.tryLoad: only reads user-code IRs (the closure
            //         saved in app_functions is loweredFunctions, which is user
            //         code only — stdlib is re-resolved from PrecompiledStdlib
            //         when computeReachableClosure runs on cache hit).
            //       - Unresolved-hash check (BuildCache.collectUnresolvedHashes):
            //         already ORs PrecompiledStdlib.containsKey before falling
            //         back to store.blobExists, so stdlib presence in the store
            //         is redundant.
            //
            //     The one thing we lose: edges from stdlib functions in the
            //     `edges` table — LSP find-references into stdlib won't return
            //     stdlib-to-stdlib edges from the user's cache. LSP can still
            //     read them from the bundled stdlib snapshot if needed (or via
            //     a future shared install-time store).

            // 3. Validate entry function — must exist and have shape `{} -> {} <*>`
            //    (effects allowed, ability constraints allowed, dict params hidden).
            //
            // On cache hits we skip this entirely: the IR couldn't have been
            // cached if it hadn't already passed entry validation at the
            // original compile time. typedModule is only populated on the
            // fresh-compile path.
            val entryName = appConfig.entry
            if (typedModuleForValidation != null) {
                val decls = typedModuleForValidation.decls.filterIsInstance<TypedLetDecl>()
                EntryPointCheck.entryDiagnostic(decls, entryName, metadataForValidation, effectsForValidation, performerEffectsForValidation,
                    source = source, projectRoot = currentDir)?.let { d ->
                    println(d.render(source))
                    kotlin.system.exitProcess(4)
                }
            }

            // What this IR was compiled from, taken now (the files the compile
            // read) and recorded once the IR is in the store (BuildInputs).
            val readSources = if (cached != null) emptyList() else
                com.mezze.language.typechecker.ModuleResolver.loadedSources().map { (f, h) -> File(f) to h } + (appFile to sourceHash)
            // The record of them worked out beside packing (a digest of every function's hash, a stat of
            // every source), and written only once the IR it names is in the store (below).
            val inputsPrepared = if (cached != null) null else java.util.concurrent.CompletableFuture.supplyAsync({
                com.mezze.language.typechecker.PhaseTiming.phase(null, "inputs-prepare") {
                    BuildInputs.prepare(currentDir, manifestText, began, readSources,
                        BuildInputs.irDigest(loweredFunctions.functionHashes().map { it.hex }, performerRecords))
                }
            }) { r -> Thread(r, "mez-build-inputs").apply { isDaemon = true }.start() }

            // 4. Resolve output directory + create it.
            //    Layout:
            //      single app:  <out>/<package>.jar + <out>/<package> launcher
            //      multi app:   <out>/<app-name>/<app-name>.jar + ../<app-name>
            //                   (nested so multiple apps don't collide flat)
            val outRoot = outRootDir
            val targetDir = if (manifest.app.size > 1) File(outRoot, appConfig.name) else outRoot
            targetDir.mkdirs()

            val outputJarName = if (manifest.app.size == 1) "${manifest.`package`.name}" else appConfig.name

            // 5b. Compute the FunctionIR closure the runtime will need
            //     (user code + reachable stdlib). Same logic the native
            //     build uses — single source of truth.
            // Reachable IR, comptime folded, chains canonicalized — see
            // NativeBuildPath.finalizeClosure for why the fold belongs here and
            // not earlier.
            // Final IR the last build kept, packed as it was where nothing it depends on changed.
            val finalSession = if (cached == null && !nativeBuild) com.mezze.language.typechecker.compiler.FinalPrograms.last else null
            val reusedPack = finalSession?.packed(performerRecords) { referenced -> NativeBuildPath.stdlibPerformersReferenced(referenced, performerRecords) }
            if (timing && finalSession != null) System.err.println("[final] reused=${reusedPack != null} computed=${finalSession.dirty?.size} full=${finalSession.fullBecause}")
            if (reusedPack != null && com.mezze.language.store.StoreVerification.enabled) {
                // Checked, not trusted: the closure packed from scratch must be the same bytes.
                val scratch = NativeBuildPath.finalizeClosure(loweredFunctions.toList(), performerRecords, codebase)
                val bytes = StoreSerialization.serializeFunctionIRListSequential(scratch.functions)
                check(bytes.contentEquals(reusedPack.bytes) && scratch.performerRecords.map { it.toList() } == reusedPack.performerRecords.map { it.toList() }) {
                    "final IR reused a stale function: the closure packed from kept final IR differs from it packed from scratch " +
                        "(${reusedPack.size} vs ${scratch.functions.size} functions)"
                }
            }
            val embedded = if (reusedPack != null) NativeBuildPath.EmbeddedClosure(emptyList(), reusedPack.performerRecords, false)
                // A native build carries only the user code its entry reaches (the jar's closure keeps the
                // whole program: the kept final IR it is packed from is the whole program).
                else NativeBuildPath.finalizeClosure(loweredFunctions, performerRecords, codebase, entryHash.takeIf { nativeBuild })
            val closure = embedded.functions
            if (timing) System.err.println("[${ms()}ms] runtime closure (${reusedPack?.size ?: closure.size} fns, ${embedded.performerRecords.size} performers)")

            // 6. Create runnable JAR — clones mezze-runtime.jar (slim
            //    interpreter + Truffle, no parser/typechecker/CLI/LSP),
            //    appends the user's app as a pair of CBOR resources that
            //    EmbeddedAppLoader decodes on boot.
            val jarFile = File(targetDir, "$outputJarName.jar")
            // The app, serialized once for the jar.
            val packed = com.mezze.language.typechecker.PhaseTiming.phase(null, "jar-cbor") {
                fun meta(sizes: List<Int>) =
                    NativeBuildPath.packEmbeddedAppMeta(appConfig.name, entryHash.hex, appConfig.entry, embedded.performerRecords, irElementSizes = sizes,
                        engine = NativeBuildPath.EngineLayers(effectiveApp.engineFromToml, effectiveApp.engineFromFlags))
                // The CBOR list as its slices — the list's two framing bytes around its elements — never
                // joined, and STORED in the jar: no deflate at build, no inflate at the app's start.
                val open = byteArrayOf(0x9F.toByte()); val close = byteArrayOf(0xFF.toByte())
                fun part(b: ByteArray, from: Int = 0, len: Int = b.size) = AppJar.Data.Part(b, from, len)
                if (reusedPack != null) {
                    // Fresh encodings and the store's elements, handed to the jar as they are read.
                    val size = 2L + reusedPack.sizes.sumOf { it.toLong() }
                    AppJar.Data.stored(size) { sink -> sink(open); reusedPack.emit(0, reusedPack.size, sink); sink(close) } to meta(reusedPack.sizes.toList())
                } else {
                    val elements = closure.parallelStream().map { com.mezze.language.store.StoreSerialization.serializeFunctionIRElement(it) }.toList()
                    finalSession?.packedFully(closure, elements, embedded.hadComptime)
                    AppJar.Data(listOf(part(open)) + elements.map { part(it) } + part(close), stored = true) to meta(elements.map { it.size })
                }
            }
            // Kept for the next build, beside the rest of the store write.
            // Worked out on a thread of its own, beside the store write; written by the thread that writes the store,
            // after it — one writer on the connection, so neither's transaction takes in the other's rows.
            finalSession?.let { s ->
                val prepared = java.util.concurrent.CompletableFuture.supplyAsync({ com.mezze.language.typechecker.PhaseTiming.phase(null, "final-keep-prepare") { s.prepareKeep() } }) { r -> Thread(r, "mez-final-keep").start() }
                persisting = (persisting ?: Persist.start {}).then {
                    com.mezze.language.typechecker.PhaseTiming.phase(null, "final-keep") { prepared.join()?.invoke() }
                    store.checkpointSoon()
                }
            }

            val runtimeJar = findRuntimeJar() ?: run {
                println("Error: mezze-runtime.jar not found. Reinstall mez with `./gradlew :cli:installNative`.")
                kotlin.system.exitProcess(1)
            }

            com.mezze.language.typechecker.PhaseTiming.phase(null, "jar-write") {
                createStandaloneJar(jarFile, runtimeJar, packed.first, packed.second, File(currentDir, ".mez/build/jar-template"))
            }
            if (timing) System.err.println("[${ms()}ms] standalone JAR packed (allocated ${com.mezze.language.typechecker.PhaseTiming.totalAlloc() / 1_000_000} MB)")

            // 8. Generate launcher scripts (Unix sh + Windows bat). They run
            //    `java -jar <app>.jar` with the options the runtime NEEDS
            //    (LAUNCHER_REQUIRED_OPTS) and then the app's configured ones —
            //    Mezze.toml `jvm`, the run-time MEZZE_JAVA_OPTS, `--jvm-opt` —
            //    so the later one wins. No CDS, heap cap or GC choice of our own.
            // The project's [jars] / [maven] jars (graalpy, graaljs, …) as the ONE
            // merged jar `mez dev` runs with (polyglotJars, resolved up front):
            // shipped as `lib/deps.jar` beside the launcher, which names it
            // relative to itself, so the built app is self-contained and
            // relocatable. Jars an older build copied in one by one are removed.
            // Nothing for a project without jars.
            val bundledLib = File(targetDir, "lib")
            val launcherExtraCp = polyglotJars.map { src ->
                bundledLib.mkdirs()
                val dest = File(bundledLib, com.mezze.language.cli.`package`.JarSet.JAR_NAME)
                // The store's jar is content-addressed: same size and time is the same jar.
                if (dest.length() != src.length() || dest.lastModified() != src.lastModified()) {
                    java.nio.file.Files.copy(src.toPath(), dest.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
                }
                "lib/${dest.name}"
            }
            bundledLib.listFiles { f -> f.isFile && f.name.endsWith(".jar") && "lib/${f.name}" !in launcherExtraCp }
                ?.forEach { it.delete() }
            if (bundledLib.isDirectory && bundledLib.list()?.isEmpty() == true) bundledLib.delete()

            // No class-data archive: a build is the jar and its launchers (user
            // decision). One an earlier build left would be stale — removed.
            File(targetDir, "$outputJarName.jsa").delete()
            File(targetDir, "lib/mezze-runtime.jar").delete()

            val unixLauncher = File(targetDir, outputJarName)
            val launcherOpts = LauncherOpts(effectiveApp.jvmFromToml, effectiveApp.jvmFromFlags)
            unixLauncher.writeText(unixLauncherScript(jarFile.name, launcherExtraCp, launcherOpts))
            unixLauncher.setExecutable(true, false)
            val winLauncher = File(targetDir, "$outputJarName.bat")
            winLauncher.writeText(windowsLauncherScript(jarFile.name, launcherExtraCp, launcherOpts))
            // A .jsa an older mez trained would be stale beside this jar; nothing reads it now.
            File(targetDir, "$outputJarName.jsa").delete()
            if (timing) System.err.println("[${ms()}ms] launchers written")
            // The jar's sidecars — each declared language's provider manifest and
            // install, as a native binary gets them — so the built app finds its
            // guests' configuration wherever it is copied, not only in the project.
            NativeBuildPath.bundlePolyglotAssets(jarFile, polyglot, timing) { ms() }

            // 8. Optional: produce a native executable.
            //    quick (default): shell + CBOR tail-append. Seconds.
            //    full: native-image builds a runtime for this app. ~77 s.
            var nativeBinary: File? = null
            if (nativeBuild) {
                println()
                // The closure + metadata a native build carries, as one CBOR list and
                // its metadata: what a quick build appends and a full one bakes into the image.
                val (fnBytes, metaBytes) = NativeBuildPath.packEmbeddedAppCbor(
                    closure = closure,
                    appName = appConfig.name,
                    entryHash = entryHash.hex,
                    entryName = appConfig.entry,
                    performerRecords = embedded.performerRecords,
                    engine = NativeBuildPath.EngineLayers(effectiveApp.engineFromToml, effectiveApp.engineFromFlags),
                )
                // polyglot config resolved once up front. NativeBuildPath uses it
                // to (a) enable the guest language at native-image time and (b)
                // bundle the providers' installs + JVM classpath next to the binary.
                if (fullBuild) {
                    println("Building native binary, full (native-image builds a runtime for this app, ~77 s)...")
                    for (id in polyglot.languages.keys) {
                        println("  [polyglot.$id] declared — building it in + bundling its provider's install")
                    }
                    if (polyglot.jvmClasspath.isNotEmpty()) {
                        println("  [polyglot.jvm] detected — embedding ${polyglot.jvmClasspath.size} classpath jar(s)")
                    }
                    nativeBinary = NativeBuildPath.build(
                        jarFile = jarFile,
                        outputDir = targetDir,
                        outputName = "$outputJarName-native",
                        fnBytes = fnBytes,
                        metaBytes = metaBytes,
                        polyglot = polyglot,
                        extraClasspath = nativeImageJars,
                        nativeOptions = effectiveApp.nativeOptions.map { it.value },
                        timing = timing,
                        relativeTime = { (System.nanoTime() - startTime) / 1_000_000 },
                    )
                } else {
                    println("Building native binary, quick (the toolchain's prebuilt runtime + this app)...")
                    if (polyglot.hasGuests || polyglot.jvmClasspath.isNotEmpty()) {
                        println("  [polyglot.*] declared — bundling provider installs / classpath jars next to binary")
                    }
                    nativeBinary = NativeBuildPath.buildQuick(
                        outputDir = targetDir,
                        outputName = "$outputJarName-native",
                        fnBytes = fnBytes,
                        metaBytes = metaBytes,
                        polyglot = polyglot,
                        extraClasspath = nativeImageJars,
                        timing = timing,
                        relativeTime = { (System.nanoTime() - startTime) / 1_000_000 },
                    )
                }
            }

            // A native build was requested but produced no binary → native-image
            // failed (it already reported why, honoring --verbose). Fail loudly
            // instead of printing a green "✓ built" summary that omits the native
            // artifact — the old behaviour reported success on a failed build.
            if (nativeBuild && nativeBinary == null) {
                throw com.mezze.language.cli.MezzeCliError(
                    "native build failed — no binary produced",
                    hint = "re-run with --verbose for the native-image output",
                )
            }

            // The store holds this compile now — or the build fails here, as it
            // did when the write ran first.
            persisting?.join()
            // Recorded only now: the entry passed (a cache hit skips that check),
            // and the IR the record names is in the store.
            val inputsDigest: String? = if (cached != null) inputsNow?.inputs else com.mezze.language.typechecker.PhaseTiming.phase(null, "inputs-record") {
                BuildInputs.commit(currentDir, appConfig.name, inputsPrepared!!.join())
            }

            // What the summary names: the JVM launcher always (sized by the jar it
            // runs), the native binary when built.
            val summaryArtifacts = buildList {
                add(BuildStamp.Artifact("jar", unixLauncher))
                if (nativeBinary != null) add(BuildStamp.Artifact("native", nativeBinary))
            }
            // Nothing to do next time, unless something here changes (BuildStamp).
            // Not for `comptime` (it may read the world when it runs) nor polyglot
            // (its sidecar assets are not tracked file by file).
            val polyglotProject = polyglot.hasGuests || polyglot.jvmClasspath.isNotEmpty() || polyglotJars.isNotEmpty()
            if (inputsDigest != null && !embedded.hadComptime && !polyglotProject) {
                val written = buildList {
                    add(jarFile); add(unixLauncher); add(winLauncher)
                    if (nativeBinary != null) add(nativeBinary)
                }
                BuildStamp.record(currentDir, appConfig.name, inputsDigest, buildOptions, summaryArtifacts, written)
            }

            printSummary(currentDir, appConfig.name, summaryArtifacts, (System.nanoTime() - startTime) / 1_000_000, warningCount)

        } catch (e: com.mezze.language.cli.MezzeCliError) {
            // Already a graceful, typed error (e.g. native build produced no
            // binary) — let the top-level boundary render it (message + hint,
            // trace only under --verbose) rather than flattening it here.
            throw e
        } catch (e: Exception) {
            System.err.println(CliMessages().buildFailed(e.message))
            if (com.mezze.language.cli.CliContext.verbose) e.printStackTrace()
            kotlin.system.exitProcess(1)
        } finally {
            // Read ahead and not taken (a build that failed before lowering): not for any later run.
            com.mezze.language.typechecker.compiler.FinalPrograms.dropReadAhead()
            // A build that failed while the store was being written still lets
            // the write finish before the store closes.
            persisting?.await()
            // Wait for the incremental checked-module cache's async writers before
            // the store closes, so the next build reuses what this one checked.
            com.mezze.language.typechecker.PhaseTiming.phase(null, "end-flush") { com.mezze.language.typechecker.module.CheckedModuleCache.flush() }
            com.mezze.language.typechecker.PhaseTiming.phase(null, "store-close") { store.close() }
            if (timing) System.err.println("[${(System.nanoTime() - buildStarted) / 1_000_000}ms] store closed")
        }
    }

    /**
     * Output of a fresh compile: the data the jar-packing code needs,
     * plus the TypedModule for entry-point validation. Mirrors
     * TypeCheckRunner's success shape minus fields the build path doesn't
     * read.
     */
    private data class CompiledApp(
        val loweredFunctions: List<FunctionIR>,
        val performerRecords: List<Array<String>>,
        val typedModule: com.mezze.language.typedast.TypedModule?,
        val metadataByHash: Map<com.mezze.language.typedast.Hash, com.mezze.language.parsedast.ParsedMetadata>,
        val allEffects: Map<String, com.mezze.language.parsedast.ParsedEffectDecl> = emptyMap(),
        val performerEffects: Map<String, Set<String>> = emptyMap(),
        // Warnings from the fresh typecheck (0 on a cache hit — we didn't
        // re-typecheck, so there's nothing new to report).
        val warningCount: Int = 0,
        /** Writes the compile into the store, for the next build's cache and the codebase index. */
        val persist: () -> Unit = {},
    )

    /**
     * Full parse + typecheck + lower path. Writes the result back to the
     * store so the next `mez build` / `mez dev` can hit the cache. Calls
     * exitProcess on parse / typecheck errors (matching prior behaviour).
     */
    private fun compileFromSource(
        store: SQLiteMezzeStore,
        source: String,
        sourceHash: String,
        appFile: File,
        appName: String,
        entryName: String,
        modulePath: String,
        currentDir: File,
        timing: Boolean,
        ms: () -> Long,
    ): CompiledApp {
        val parser = MezzeParser()
        // Named relative to the project (SourcePaths): the same bytes wherever the project is.
        val parseResult = parser.parseWithRecovery(source, file = com.mezze.language.parsedast.SourcePaths.name(appFile.toPath(), currentDir.toPath()))
        if (parseResult.errors.isNotEmpty()) {
            println(ParseErrorFormatter.formatAll(parseResult.errors))
            kotlin.system.exitProcess(3)
        }
        val ast = parseResult.module
        if (timing) System.err.println("[${ms()}ms] parsed")

        // Pre-load typed modules from cache.sqlite so the typechecker
        // only re-typechecks modules whose source actually changed.
        // Stdlib comes from PrecompiledStdlib (no SQLite round-trip);
        // user modules in the entry's import closure come from store.
        // Without this every `mez build` re-typechecks every imported
        // module from scratch.
        StoreHydrator.hydrate(store, modulePath, timing = timing)

        // #46: load precompiled dependency IR so the typechecker serves it
        // instead of re-lowering deps. No-op when no dep has a compiled store.
        DepStoreLoader.load(currentDir)

        val typeChecker = TypeChecker(strictTopLevel = true)
        val rawResult = try {
            typeChecker.checkParsedModule(ast, currentDir.toPath(), enablePrelude = true)
        } catch (e: TypeCheckError) {
            println(ErrorFormatter.format(e, source))
            kotlin.system.exitProcess(4)
        }
        if (rawResult is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Failure) {
            println(TypeCheckRunner.formatErrors(rawResult, source))
            kotlin.system.exitProcess(4)
        }
        val typeCheckResult = TypeCheckRunner.wrapSuccess(
            rawResult as com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Success
        )
        // The summary counts these; say what they are.
        for (w in rawResult.warnings) {
            System.err.println(com.mezze.language.langservice.printing.ErrorFormatter.formatWarning(w, source))
            System.err.println()
        }
        if (timing) System.err.println("[${ms()}ms] typechecked + lowered (${typeCheckResult.loweredFunctions.size} fns)")

        // Front-door name→hash: resolve the entry decl's content hash; persist
        // the HASH as the entry identity (entryName kept as display metadata).
        val entryHash = typeCheckResult.loweredFunctions.firstNamed(entryName)?.hash
            ?: run {
                println(EntryPointCheck.Diagnostic(
                    com.mezze.language.parsedast.diagnostics.ErrorCode.V0512_ENTRY_SIGNATURE,
                    EntryPointCheck.missingEntryMessage(entryName, typeCheckResult.loweredFunctions.map { it.name }),
                ).render())
                kotlin.system.exitProcess(4)
            }
        // Scatter result into store so next run hits the cache. Returned, not
        // run: the caller runs it beside packing the artifacts (see [Persist]).
        val persist = {
            // Read here, beside packing, not before it: the trees of unchanged imports come
            // out of the store, and on an edit that was 110 ms on the way to the jar.
            // A module's tree read only when the write asks for that module (one it indexes), not every module's.
            val depParsedModules = object : AbstractMap<String, com.mezze.language.parsedast.ParsedModule>() {
                override val entries by lazy { com.mezze.language.typechecker.ModuleResolver.getAllParsedModules().entries }
                override fun get(key: String) = com.mezze.language.typechecker.ModuleResolver.parsedModuleOf(key)
                override fun containsKey(key: String) = get(key) != null
            }
            com.mezze.language.typechecker.PhaseTiming.phase(null, "store-populate") {
                StorePopulator.populate(
                    store, typeCheckResult, modulePath,
                    appFile.absolutePath, sourceHash,
                    entrySource = source,
                    parsedModule = ast,
                    loadedParsedModules = depParsedModules,
                    // What the last build of this app wrote is in the store whole.
                    stored = store.getAppFunctionHashes(appName).toHashSet(),
                    // The program's final IR is kept once, packed (FinalPrograms), not in each function's blob.
                    keepIR = false,
                    app = appName,
                ) {
                    store.putApp(appName, entryHash, entryName, modulePath, appFile.absolutePath)
                    store.setAppPerformerRecords(appName, typeCheckResult.performerRecords)
                }
            }
            if (timing) System.err.println("[${ms()}ms] store populated")
            // What it wrote is copied from the log into the file beside the rest of the build, not all at close.
            store.checkpointSoon()
        }

        return CompiledApp(
            loweredFunctions = asStored(store, typeCheckResult.loweredFunctions),
            performerRecords = typeCheckResult.performerRecords,
            typedModule = typeCheckResult.typedModule,
            metadataByHash = typeCheckResult.metadataByHash,
            allEffects = typeCheckResult.allEffects,
            performerEffects = typeCheckResult.performerEffects,
            warningCount = typeCheckResult.warnings.size,
            persist = persist,
        )
    }

    /**
     * [fresh], each function as the store now holds it under its hash.
     *
     * A hash names a function's CONTENT; where it was written is not part of it.
     * So two functions can share one — a user's `{} -> {}` and the identical one
     * in `std::effects::http` — while differing in their source positions, and
     * the store keeps whichever it was given first. A build from the cache reads
     * the store's copy; a fresh compile used to carry its own, so the same
     * sources packed different bytes on the first build after a recompile and a
     * native build's up-to-date check missed. Taking the stored copy here makes
     * the fresh build the cached one, byte for byte.
     */
    internal fun asStored(store: SQLiteMezzeStore, fresh: List<FunctionIR>): List<FunctionIR> = fresh.map { fn ->
        val stored = store.getIR(fn.hash) ?: return@map fn
        if (stored.contentEquals(StoreSerialization.serializeFunctionIR(fn))) fn
        else StoreSerialization.deserializeFunctionIR(stored)
    }

    /**
     * The `java` options a built app's launcher passes, in order:
     *
     *  1. [LAUNCHER_REQUIRED_OPTS] — what the runtime cannot run without;
     *  2. the app's Mezze.toml `jvm`;
     *  3. `$MEZZE_JAVA_OPTS`, read when the launcher RUNS (it APPENDS — it no
     *     longer replaces anything);
     *  4. `--jvm-opt` values given to `mez build`.
     *
     * No heap size, GC choice or CDS of mez's own: those are the app's to set in
     * `jvm` (the JVM's own heap default is a share of the machine's memory, never
     * a fixed size).
     *
     * The JVM lets a later option win, so this is the precedence flag > env >
     * Mezze.toml > default, applied at launch time.
     */
    data class LauncherOpts(val fromToml: List<String>, val fromFlags: List<String>)

    companion object {
        /**
         * How large the `mez dev` runtime's heap may grow, when `MEZZE_JAVA_OPTS` / `jvm` do not say: a share of the
         * machine's memory, never a fixed size. (A built app's launcher sets none: that is the app's `jvm`.)
         */
        const val HEAP_OPT = "-XX:MaxRAMPercentage=80"

        /** Main class of the standalone jar (see createStandaloneJar's MANIFEST). */
        const val APP_MAIN_CLASS = "com.mezze.interpreter.standalone.MezzeAppMain"

        /**
         * The options a built app cannot run without — not tuning. No heap cap,
         * GC choice or CDS: those belong in the app's `jvm`.
         *
         *  - `--enable-native-access` / `--sun-misc-unsafe-memory-access=allow`:
         *    SQLite (JNI) and Truffle (sun.misc.Unsafe) use both legitimately;
         *    without them the JVM warns on every start.
         *  - `--add-modules=jdk.incubator.vector,jdk.internal.vm.ci`: VectorOps
         *    (SIMD seq kernels, loaded eagerly) and the Graal JIT that Truffle
         *    compiles Mezze code with.
         *  - `CUSTOMIZE_THRESHOLD=-1`: BUG 78 — Truffle 25.0.2's virtual-thread
         *    mount hook recurses through MethodHandle customisation
         *    (InternalError: StackOverflowError on a ForkJoinPool worker);
         *    customisation off removes the recursion. A correctness flag.
         *
         * NOTE: the JVM prints "WARNING: Using incubator modules:
         * jdk.incubator.vector" at startup whenever that module is added, and no
         * flag turns it off; the Unix launcher drops that one line through a
         * named pipe and still `exec`s java ([incubatorNoticeFilter]). Never add
         * -XX:TieredStopAtLevel=1: it disables the Graal JIT Truffle needs.
         */
        val LAUNCHER_REQUIRED_OPTS = listOf(
            "-Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1",
            "--enable-native-access=ALL-UNNAMED",
            "--sun-misc-unsafe-memory-access=allow",
            "--add-modules=jdk.incubator.vector,jdk.internal.vm.ci",
        )

        /**
         * The launcher's `exec java …` line. With NO extra jars, keep the exact
         * `-jar "$JAR"` invocation (unchanged behaviour for the common case).
         * With polyglot/[jars] present, java forbids `-jar` + `-cp`, so build an
         * explicit classpath — jar FIRST so its embedded app CBOR still
         * resolves — and name the main class. Pure so it's unit-testable.
         */
        fun unixLaunchLine(extraCp: List<String>): String = if (extraCp.isEmpty()) {
            "exec \"\$JAVA\" \$OPTS -jar \"\$JAR\" \"\$@\""
        } else {
            val cp = (listOf("\$JAR") + extraCp.map { "\$DIR/$it" }).joinToString(":")
            "exec \"\$JAVA\" \$OPTS -cp \"$cp\" $APP_MAIN_CLASS \"\$@\""
        }

        /**
         * The launcher lines that drop the JVM's incubator-module notice from stderr and nothing else. The notice is written by
         * the module system before any program code runs, so only the launcher can hide it. A filter fed by a pipe would cost the
         * `exec` (signals would reach the shell, not the JVM); a NAMED pipe does not: the filter reads the fifo, the shell
         * points its own stderr at it, and `exec java` keeps the shell's process. The filter ignores Ctrl-C so it outlives the
         * JVM's own shutdown output. Skipped when `MEZZE_SHOW_JVM_WARNINGS` is set, or when no fifo can be made.
         * stderr is a pipe while it runs: a partial line (no newline) reaches the terminal at the next newline.
         */
        fun incubatorNoticeFilter(): String = """
            if [ -z "${'$'}{MEZZE_SHOW_JVM_WARNINGS:-}" ]; then
                command -v grep >/dev/null 2>&1 && MEZZE_ERR_DIR="${'$'}(mktemp -d "${'$'}{TMPDIR:-/tmp}/mezze.XXXXXX" 2>/dev/null)" && mkfifo "${'$'}MEZZE_ERR_DIR/err" 2>/dev/null && {
                    ( trap '' INT; grep --line-buffered -v '^WARNING: Using incubator modules' < "${'$'}MEZZE_ERR_DIR/err" >&2 ) &
                    exec 2> "${'$'}MEZZE_ERR_DIR/err"
                    rm -rf "${'$'}MEZZE_ERR_DIR"
                }
            fi
        """.trimIndent()

        /** Windows .bat counterpart of [unixLaunchLine]. */
        fun windowsLaunchLine(extraCp: List<String>): String = if (extraCp.isEmpty()) {
            "\"%MEZZE_JAVA%\" %OPTS% -jar \"%JAR%\" %*"
        } else {
            val cp = (listOf("%JAR%") + extraCp.map { "%DIR%${it.replace('/', '\\')}" }).joinToString(";")
            "\"%MEZZE_JAVA%\" %OPTS% -cp \"$cp\" $APP_MAIN_CLASS %*"
        }

        /** One sh single-quoted word holding [opts] separated by spaces (validated: no option holds whitespace). */
        private fun shWord(opts: List<String>): String =
            "'" + opts.joinToString(" ").replace("'", "'\\''") + "'"

        /** The Unix launcher. Pure — unit-tested. */
        fun unixLauncherScript(jarName: String, extraCp: List<String>, opts: LauncherOpts): String = """
            #!/usr/bin/env sh
            # Auto-generated by `mez build`.
            # JVM options, later wins: required, then Mezze.toml `jvm`, then
            # ${'$'}MEZZE_JAVA_OPTS (read now, at launch), then `mez build --jvm-opt`.
            #   MEZZE_JAVA_OPTS='-Dmy.option=1' ./<app>
            # To override the java binary:
            #   MEZZE_JAVA=/path/to/java ./<app>

            set -e
            DIR="${'$'}(cd "${'$'}(dirname "${'$'}0")" && pwd)"
            JAR="${'$'}DIR/$jarName"

            if [ ! -f "${'$'}JAR" ]; then
                echo "Error: ${'$'}JAR not found" >&2
                exit 1
            fi

            JAVA="${'$'}{MEZZE_JAVA:-java}"
            REQUIRED_OPTS=${shWord(LAUNCHER_REQUIRED_OPTS)}
            TOML_OPTS=${shWord(opts.fromToml)}
            FLAG_OPTS=${shWord(opts.fromFlags)}
            # Split OPTS on whitespace below, but never glob an option like -Dx=*.
            set -f
            OPTS="${'$'}REQUIRED_OPTS ${'$'}TOML_OPTS ${'$'}{MEZZE_JAVA_OPTS:-} ${'$'}FLAG_OPTS"

            ${incubatorNoticeFilter().replace("\n", "\n            ")}
            ${unixLaunchLine(extraCp)}
        """.trimIndent() + "\n"

        /** The Windows launcher. Pure — unit-tested. */
        fun windowsLauncherScript(jarName: String, extraCp: List<String>, opts: LauncherOpts): String {
            val required = LAUNCHER_REQUIRED_OPTS.joinToString(" ")
            return """
                @echo off
                REM Auto-generated by `mez build`.
                REM JVM options, later wins: required, then Mezze.toml `jvm`, then
                REM %MEZZE_JAVA_OPTS% (read at launch), then `mez build --jvm-opt`.
                setlocal
                set "DIR=%~dp0"
                set "JAR=%DIR%$jarName"
                if not exist "%JAR%" (
                    echo Error: %JAR% not found 1>&2
                    exit /b 1
                )
                if "%MEZZE_JAVA%"=="" set "MEZZE_JAVA=java"
                set "OPTS=$required ${opts.fromToml.joinToString(" ")} %MEZZE_JAVA_OPTS% ${opts.fromFlags.joinToString(" ")}"
                ${windowsLaunchLine(extraCp)}
            """.trimIndent() + "\r\n"
        }
    }

    /**
     * Create a standalone runnable JAR.
     *
     * Approach: take a copy of `mezze-runtime.jar` (the slim runtime
     * shadowJar produced by :interpreter), append two CBOR resources
     * the runtime's EmbeddedAppLoader reads at startup, and write a
     * fresh MANIFEST.MF pointing at MezzeAppMain.
     *
     * Result: a self-contained JAR that runs on JVM via
     *   `java -jar app.jar`
     * and is also the staging input for `mez build --native`.
     *
     * No SQLite, no JDBC, no parser/typechecker classes — just the
     * runtime needed to execute pre-compiled FunctionIR.
     */
    private fun createStandaloneJar(
        outputJar: File,
        runtimeJar: File,
        fnBytes: AppJar.Data,
        metaBytes: ByteArray,
        /** Where the runtime's part is kept between builds (AppJar). */
        templateDir: File,
    ) {
        // Fresh MANIFEST.MF — points at MezzeAppMain in :interpreter.
        // Multi-Release MUST be true: Truffle API is a multi-release JAR
        // and the JDK 21+ overlay of JDKAccessor is what implements
        // virtual threads. Without this header the pre-21 base class is
        // loaded and Async.spawn immediately throws
        // "VirtualThread is not supported on this JDK".
        val manifest = "Manifest-Version: 1.0\n" +
            "Main-Class: com.mezze.interpreter.standalone.MezzeAppMain\n" +
            "Multi-Release: true\n\n"
        // The runtime's entries copied whole from a template, the app's three
        // appended — the same jar as below, without re-copying ~12,000 entries.
        if (AppJar.writeData(outputJar, runtimeJar, templateDir, listOf(
                "META-INF/mezze/embedded-app.cbor" to fnBytes,
                "META-INF/mezze/embedded-app.meta" to AppJar.Data.of(metaBytes),
                "META-INF/MANIFEST.MF" to AppJar.Data.of(manifest.toByteArray()),
            ))) return
        val seen = HashSet<String>()
        org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(
            java.io.FileOutputStream(outputJar).buffered(64 * 1024)
        ).use { out ->
            // The small entries the app adds are deflated at the fastest level (the IR is stored).
            out.setLevel(java.util.zip.Deflater.BEST_SPEED)
            @Suppress("DEPRECATION")
            val src = org.apache.commons.compress.archivers.zip.ZipFile(runtimeJar)
            try {
                src.copyRawEntries(out, org.apache.commons.compress.archivers.zip.ZipArchiveEntryPredicate { e ->
                    // The manifest is ours to write; signatures would not match.
                    !AppJar.skipsRuntimeEntry(e.name) && seen.add(e.name)
                })
            } finally {
                src.close()
            }

            // Append the user's app — CBOR resources at the paths
            // EmbeddedAppLoader reads.
            // The app's entries at a fixed time (2000-01-01 00:00), as the template path writes
            // them; a zip keeps local time, so the instant whose local time is that one.
            fun localEpoch(): Long = java.time.LocalDateTime.of(2000, 1, 1, 0, 0)
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            fun put(path: String, bytes: ByteArray) {
                out.putArchiveEntry(org.apache.commons.compress.archivers.zip.ZipArchiveEntry(path).apply { time = localEpoch() })
                out.write(bytes)
                out.closeArchiveEntry()
            }
            // The IR STORED, as the template path writes it: its size and CRC go in the header.
            val ir = fnBytes.joined()
            out.putArchiveEntry(org.apache.commons.compress.archivers.zip.ZipArchiveEntry("META-INF/mezze/embedded-app.cbor").apply {
                time = localEpoch()
                method = java.util.zip.ZipEntry.STORED; size = ir.size.toLong(); compressedSize = ir.size.toLong()
                crc = java.util.zip.CRC32().apply { update(ir) }.value
            })
            out.write(ir)
            out.closeArchiveEntry()
            put("META-INF/mezze/embedded-app.meta", metaBytes)

            put("META-INF/MANIFEST.MF", manifest.toByteArray())
        }
    }

    /**
     * Locate `mezze-runtime.jar` — the slim runtime jar user-app builds
     * clone into their output. Two sources:
     *
     *   1. Production: `~/.mezze/lib/mezze-runtime.jar`, laid down by
     *      `:cli:installRuntime`. Used by both native `mez` (where
     *      `protectionDomain.codeSource.location` is null) and the
     *      installed JVM jar.
     *   2. Dev: `<mezze.project.root>/interpreter/build/libs/mezze-runtime.jar`,
     *      for gradle / IDE runs.
     *
     * Returns null if neither exists — caller surfaces a clear error.
     */
    private fun findRuntimeJar(): File? {
        // Production install (self-located to this toolchain's lib).
        com.mezze.language.cli.MezzeHome.runtimeJar.takeIf { it.isFile }?.let { return it }
        // Dev / IDE.
        System.getProperty("mezze.project.root")?.let { root ->
            val dev = File(root, "interpreter/build/libs/mezze-runtime.jar")
            if (dev.isFile) return dev
        }
        return null
    }

    /** Record dependency edges from a FunctionIR body into the store. */
    private fun collectEdgesFromIR(
        fnIR: com.mezze.language.truffleir.FunctionIR,
        store: SQLiteMezzeStore,
        fromHash: com.mezze.language.typedast.Hash
    ) {
        fun walk(node: com.mezze.language.truffleir.NodeIR) {
            when (node) {
                is com.mezze.language.truffleir.CallDirectIR -> {
                    try { store.addEdge(fromHash, node.targetHash, com.mezze.language.store.EdgeKind.CALLS) } catch (_: Exception) {}
                    node.args.forEach { walk(it) }
                }
                is com.mezze.language.truffleir.PartialApplyDirectIR -> {
                    try { store.addEdge(fromHash, node.targetHash, com.mezze.language.store.EdgeKind.CALLS) } catch (_: Exception) {}
                    node.partialFields.forEach { walk(it.value) }
                }
                is com.mezze.language.truffleir.MakeLambdaIR -> {
                    try { store.addEdge(fromHash, node.functionHash, com.mezze.language.store.EdgeKind.CALLS) } catch (_: Exception) {}
                }
                is com.mezze.language.truffleir.HandleIR -> {
                    walk(node.body)
                    for (h in node.handlers) {
                        try { store.addEdge(fromHash, h.handlerHash, com.mezze.language.store.EdgeKind.REFERENCES) } catch (_: Exception) {}
                        try { store.addEdge(fromHash, h.effectHash, com.mezze.language.store.EdgeKind.REFERENCES) } catch (_: Exception) {}
                    }
                }
                is com.mezze.language.truffleir.PerformOpIR -> {
                    try { store.addEdge(fromHash, node.effectHash, com.mezze.language.store.EdgeKind.REFERENCES) } catch (_: Exception) {}
                    walk(node.arg)
                }
                is com.mezze.language.truffleir.BlockIR -> {
                    for (s in node.stmts) when (s) {
                        is com.mezze.language.truffleir.StmtIR.Let -> walk(s.value)
                        is com.mezze.language.truffleir.StmtIR.Expr -> walk(s.node)
                    }
                    walk(node.result)
                }
                is com.mezze.language.truffleir.CallLocalIR -> walk(node.arg)
                is com.mezze.language.truffleir.CallNativeIR -> {
                    walk(node.arg); node.args.forEach { walk(it) }
                }
                is com.mezze.language.truffleir.CallIndirectIR -> { walk(node.function); walk(node.arg) }
                is com.mezze.language.truffleir.CallIndirectScalarIR -> { walk(node.function); node.args.forEach { walk(it) } }
                is com.mezze.language.truffleir.MakeRecordIR -> node.fields.forEach { walk(it.value) }
                is com.mezze.language.truffleir.ReadFieldIR -> walk(node.record)
                is com.mezze.language.truffleir.RecordUpdateIR -> { walk(node.record); node.updates.forEach { walk(it.value) } }
                is com.mezze.language.truffleir.MakeVariantIR -> node.payload?.let { walk(it) }
                is com.mezze.language.truffleir.MatchIR -> {
                    walk(node.scrutinee)
                    for (c in node.cases) { walk(c.body); c.guard?.let { walk(it) } }
                }
                is com.mezze.language.truffleir.IfIR -> { walk(node.cond); walk(node.thenBr); walk(node.elseBr) }
                is com.mezze.language.truffleir.WriteLocalIR -> walk(node.value)
                is com.mezze.language.truffleir.InlineBinaryOpIR -> { walk(node.left); walk(node.right) }
                is com.mezze.language.truffleir.InterpolatedStringIR -> {
                    for (p in node.parts) if (p is com.mezze.language.truffleir.StringPartIR.Expr) walk(p.node)
                }
                is com.mezze.language.truffleir.MakeSeqIR -> {
                    for (e in node.elements) when (e) {
                        is com.mezze.language.truffleir.SeqElementIR.Regular -> walk(e.node)
                        is com.mezze.language.truffleir.SeqElementIR.Spread -> walk(e.node)
                    }
                }
                is com.mezze.language.truffleir.SeqGetIR -> { walk(node.seq); walk(node.index) }
                is com.mezze.language.truffleir.DictMethodCallIR -> walk(node.arg)
                is com.mezze.language.truffleir.ReadGlobalByHashIR -> {
                    try { store.addEdge(fromHash, node.hash, com.mezze.language.store.EdgeKind.REFERENCES) } catch (_: Exception) {}
                }
                is com.mezze.language.truffleir.ReadGlobalFnByHashIR -> {
                    try { store.addEdge(fromHash, node.hash, com.mezze.language.store.EdgeKind.REFERENCES) } catch (_: Exception) {}
                }
                is com.mezze.language.truffleir.EffectBindingIR -> {} // runtime-supplied effect binding, not a global ref
                else -> {} // leaf nodes
            }
        }
        walk(fnIR.body)
    }

    private fun sha256(content: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /**
     * How the summary names [file]: relative to the project root — what the user types to run — and absolute when
     * the out dir is outside the project (`--out-dir /tmp/x`), where a `./../..` path would only be noise.
     */
    internal fun summaryPath(root: File, file: File): String {
        val path = file.toPath().toAbsolutePath().normalize()
        val base = root.absoluteFile.toPath().normalize()
        return if (path.startsWith(base)) "./" + base.relativize(path) else path.toString()
    }

    /** The closing summary: each artifact by the command that runs it, and its size (a launcher by its jar's). */
    private fun printSummary(root: File, appName: String, artifacts: List<BuildStamp.Artifact>, buildMillis: Long, warningCount: Int) {
        val rows = artifacts.map { a ->
            // The launcher `<name>` runs `<name>.jar` beside it.
            val sized = if (a.label == "jar") File(a.file.parentFile, a.file.name + ".jar") else a.file
            Triple(a.label, summaryPath(root, a.file), sized.length())
        }
        println()
        println(CliMessages().buildSummary(
            appName = appName,
            durationLabel = formatDuration(buildMillis),
            artifacts = rows,
            warningCount = warningCount,
        ))
    }

    /** Format a duration as either "Xs" or "Xm Ys" depending on magnitude. */
    private fun formatDuration(millis: Long): String {
        val secs = millis / 1000
        return if (secs < 60) "${secs}s" else "${secs / 60}m ${secs % 60}s"
    }

}

/**
 * The fresh compile's write into the project store, on its own thread.
 *
 * It is for the NEXT build (the IR cache) and the codebase index — nothing the
 * artifacts of this one are made from — so it runs while the closure is walked,
 * and the jar packed, instead of before them. MEASURED
 * on a 96-module project: the write was 2.6 s of a 7.9 s cold build, the packing
 * after it 3.5 s.
 *
 * The main thread does not use the store meanwhile; what would (a `comptime`
 * block's codebase query) joins first. A failed write fails the build at
 * [join], as it did when the write came first.
 */
internal class Persist private constructor(private val work: () -> Unit) {
    @Volatile private var failure: Throwable? = null
    private val thread = Thread({
        try {
            work()
        } catch (t: Throwable) {
            failure = t
        }
    }, "mez-build-persist")

    /** Wait for the write; rethrow what it threw. */
    fun join() {
        thread.join()
        failure?.let { throw it }
    }

    /** Wait for the write, whatever it did. */
    fun await() {
        thread.join()
    }

    companion object {
        fun start(work: () -> Unit): Persist = Persist(work).also { it.thread.start() }
    }

    /** [work] after this write (its failure, if any, still failing the build), on the same thread's successor. */
    fun then(work: () -> Unit): Persist = start { join(); work() }
}
