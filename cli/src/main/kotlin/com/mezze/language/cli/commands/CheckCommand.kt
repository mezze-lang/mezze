package com.mezze.language.cli.commands

import com.akuleshov7.ktoml.Toml
import com.mezze.language.cli.`package`.MezzeToml
import com.mezze.language.codebase.SQLiteMezzeStore
import com.mezze.language.codebase.StorePopulator
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.allEffectsInReach
import com.mezze.language.typechecker.metadataInReach
import com.mezze.language.langservice.diagnostics.*
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.langservice.printing.ErrorFormatter
import com.mezze.language.langservice.printing.ParseErrorFormatter
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedTypeDecl
import java.io.File
import java.security.MessageDigest

/**
 * Handle `mez check` — typecheck all project files, report errors.
 *
 * Modes:
 *   mez check              — typecheck app from Mezze.toml
 *   mez check --app server — typecheck specific app
 *   mez check src/file.mz  — typecheck a single file
 */
class CheckCommand {

    /**
     * How one app's check ends when `--app-all` checks every app in turn: its exit code, carried out of the
     * app's check instead of ending the process, so the next app is checked too.
     */
    private class AppDone(val code: Int) : RuntimeException(null, null, false, false)

    /** Checking every app in turn (`--app-all`): each one's end is an [AppDone], not the process's. */
    private var everyApp = false

    /** The end of a check: the process's, or, checking every app in turn, this app's. */
    private fun exit(code: Int): Nothing = if (everyApp) throw AppDone(code) else kotlin.system.exitProcess(code)

    /** The project store, opened once for every app a run checks; and whether its closing hook is in place. */
    private var sharedStore: Lazy<SQLiteMezzeStore>? = null
    private var storeHook = false

    /** The apps this run checked, whose records a contradicted source makes forget. */
    private val checkedApps = ArrayList<String>()

    fun execute(args: List<String>, currentDir: File = File(System.getProperty("user.dir"))) {
        // The declarations' types are printed only when asked for (`--types`); by default a check says what is
        // wrong, or that nothing is.
        val quietMode = !args.contains("--types")
        val jsonMode = args.contains("--json")
        val appAll = args.contains(com.mezze.language.cli.config.ConfigFlags.APP_ALL)
        val appIndex = args.indexOf("--app")
        val appName = args.find { it.startsWith("--app=") }?.substringAfter("=")
            ?: if (appIndex >= 0 && appIndex + 1 < args.size) args[appIndex + 1] else null
        val fileArgs = args.filter { arg ->
            !arg.startsWith("-") && arg != appName &&
            !(appIndex >= 0 && args.indexOf(arg) == appIndex + 1)
        }

        if (fileArgs.size == 1 && appAll) {
            val appAllFlag = com.mezze.language.cli.config.ConfigFlags.APP_ALL
            throw com.mezze.language.cli.config.ConfigError(listOf(com.mezze.language.cli.config.ConfigProblem(
                key = appAllFlag, source = com.mezze.language.cli.config.Source.Flag(appAllFlag), value = null,
                message = "can't be used with a file: `mez check ${fileArgs[0]}` checks that file, `$appAllFlag` checks every app",
                fix = "run `mez check ${fileArgs[0]}` for the file, or `mez check $appAllFlag` for every app",
            )))
        }
        if (fileArgs.size == 1) {
            // Single file mode
            checkFile(File(fileArgs[0]), quietMode, jsonMode)
        } else {
            // Package mode
            checkPackage(currentDir, appName, quietMode, jsonMode, appAll)
        }
    }

    /**
     * [texts] on standard output, encoded once and written in one go: a project's warnings can be megabytes,
     * and printed a piece at a time through [System.out] they took longer than the check (MEASURED: 400 ms
     * for 6.8 MB at 678 modules).
     */
    /** [parts], then [after], written to standard output in one go: what was printed before them first. */
    private fun printAll(parts: List<ByteArray>, after: String = "") {
        if (parts.isEmpty() && after.isEmpty()) return
        System.out.flush()
        val out = java.io.FileOutputStream(java.io.FileDescriptor.out)
        val tail = after.toByteArray(Charsets.UTF_8)
        val bytes = java.io.ByteArrayOutputStream(parts.sumOf { it.size } + tail.size)
        for (p in parts) bytes.write(p)
        bytes.write(tail)
        bytes.writeTo(out)
        out.flush()
    }

    /** What [block] prints, not printed: any large type in it written out, as printing it would. */
    private fun captured(block: () -> Unit): String {
        val original = System.out
        val buffer = java.io.ByteArrayOutputStream()
        // Kept to be said again by a later run: any large type in it is written out here, as it is printed.
        System.setOut(java.io.PrintStream(com.mezze.language.ast.LargeTypes.ExpandingStream(buffer), true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setOut(original)
        }
        return buffer.toString(Charsets.UTF_8)
    }

    /**
     * What a passing check printed of the program itself, kept for the replay: how many [modules] it read, the
     * program's own warnings ([warnings] of them, as [text]), and what follows every file's warnings ([after]:
     * the program's summary). The other modules' warnings are kept as rows ([CheckReplay.Last.warned]).
     */
    private class Own(val modules: Int, val warnings: Int, val text: String, val after: String) {
        fun encode(): String = "$modules\n$warnings\n${text.length}\n$text$after"

        companion object {
            fun decode(s: String): Own? {
                val a = s.indexOf('\n'); if (a < 0) return null
                val b = s.indexOf('\n', a + 1); if (b < 0) return null
                val c = s.indexOf('\n', b + 1); if (c < 0) return null
                val modules = s.substring(0, a).toIntOrNull() ?: return null
                val warnings = s.substring(a + 1, b).toIntOrNull() ?: return null
                val length = s.substring(b + 1, c).toIntOrNull() ?: return null
                if (c + 1 + length > s.length) return null
                return Own(modules, warnings, s.substring(c + 1, c + 1 + length), s.substring(c + 1 + length))
            }
        }
    }

    /** The project's modules this run read: the program's own and every one it loaded ([CheckReport.moduleCount]). */
    private fun modulesRead(appFile: File): Int =
        CheckReport.moduleCount(com.mezze.language.typechecker.ModuleResolver.loadedFiles().map(::File) + appFile)

    /** The program's own warnings as printed: each followed by a blank line. */
    private fun warningsText(warnings: List<com.mezze.language.typechecker.TypeChecker.TypeCheckWarning>, source: String): String =
        if (warnings.isEmpty()) "" else captured { printWarnings(warnings, source) }

    /**
     * Every project module's warnings but [appFile]'s, as parts: those that checked, and those that failed
     * (their text's warnings, found beside their errors).
     */
    private fun otherWarningParts(appFile: File, root: File): List<CheckReport.Part> {
        val ok = ModuleWarningsOutput.of(com.mezze.language.typechecker.module.ModuleTypeChecker.warningsOf(), appFile)
        val failed = ModuleWarningsOutput.of(com.mezze.language.typechecker.module.ModuleTypeChecker.failedWarningsOf(), appFile)
        return (ok + failed).map { ModuleWarningsOutput.part(it, root) }
    }

    /** [errors] as parts, each under its file: the program's own (no origin) under [appKey]. */
    private fun errorParts(
        errors: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>, source: String, appKey: String, root: File,
    ): List<CheckReport.Part> {
        val files = HashMap<String, String?>()
        return errors.map { err ->
            val text = try { ErrorFormatter.formatReported(err, source, files) } catch (_: Exception) { err.message }
            val key = if (err.origin == null) appKey else err.loc?.file?.let { CheckReport.key(it, root) } ?: appKey
            CheckReport.Part(key, listOf(text))
        }
    }

    /**
     * A failed check's output, laid out by [CheckReport]: each file with errors, its warnings beside them;
     * then the closing lines and the summary. Exits with [exitCode].
     */
    private fun reportErrors(parts: List<CheckReport.Part>, modules: Int, codes: List<com.mezze.language.parsedast.diagnostics.ErrorCode>, exitCode: Int): Nothing {
        val counts = CheckReport.counts(parts)
        val closing = buildString {
            append("error: aborting due to ").append(counts.errors).append(if (counts.errors == 1) " previous error" else " previous errors").append('\n')
            codes.firstOrNull { ExplainDocs.hasDoc(it) }?.let { append("\nFor more information about this error, try `mez --explain ").append(it.display()).append("`.\n") }
            append('\n').append(CheckReport.summary(modules, counts)).append('\n')
        }
        printAll(CheckReport.body(parts), closing)
        exit(exitCode)
    }

    /** Every warning of the project's modules and [appWarnings], as `--json` lists them: none left out. */
    private fun allWarningsJson(appFile: File, appWarnings: List<com.mezze.language.typechecker.TypeChecker.TypeCheckWarning>): List<DiagnosticJson> {
        val ok = ModuleWarningsOutput.of(com.mezze.language.typechecker.module.ModuleTypeChecker.warningsOf(), appFile)
        val failed = ModuleWarningsOutput.of(com.mezze.language.typechecker.module.ModuleTypeChecker.failedWarningsOf(), appFile)
        return ((ok + failed).flatMap { it.warnings } + appWarnings).map { JsonDiagnosticFormatter.fromWarning(it) }
    }

    private fun checkFile(file: File, quiet: Boolean, jsonMode: Boolean) {
        if (!file.exists()) {
            if (jsonMode) {
                jsonExitWith(file.path, null,
                    DiagnosticJson(Severity.ERROR, message = "File not found: ${file.path}"),
                    exitCode = 1)
            }
            println("Error: File not found: ${file.path}")
            exit(1)
        }

        val source = file.readText()
        val projectRoot = file.toPath().toAbsolutePath().parent ?: file.toPath().toAbsolutePath()
        val absPath = file.absolutePath

        try {
            val startTime = System.nanoTime()
            val parser = MezzeParser()
            // Use parseWithRecovery so multiple parse errors surface together
            // (the throwing parseParsedModule stopped at the first one). The
            // partial ParsedModule from a failed parse is still fed to the
            // typechecker so cross-decl errors in surviving code also surface.
            // Named relative to its project (SourcePaths), as every module it imports is.
            val parseResult = parser.parseWithRecovery(source, file = com.mezze.language.typechecker.ModuleResolver.sourceName(absPath))
            val parsedModule = parseResult.module
            val parseTime = (System.nanoTime() - startTime) / 1_000_000.0

            // Text mode: print parse errors first, then continue to typecheck the partial.
            // JSON mode: collect everything into a single diagnostics list, output at end.
            if (!jsonMode && parseResult.errors.isNotEmpty()) {
                println(ParseErrorFormatter.formatAll(parseResult.errors))
            }

            val typeCheckStart = System.nanoTime()
            val typeChecker = TypeChecker(strictTopLevel = true)
            // Use the lower-level result-returning API so we can report ALL
            // type errors at once, not just the first. The previous
            // checkParsedModuleToTyped path threw the first error and dropped
            // the rest, hiding any independent errors in sibling decls.
            // Checking needs types, not IR: lowering is for build and dev.
            com.mezze.language.typechecker.Lowering.enabled = false
            val result = com.mezze.language.langservice.diagnostics.ParseCascades.result(parseResult, typeChecker.checkParsedModule(parsedModule, projectRoot, enablePrelude = true), source)
            val typeCheckTime = (System.nanoTime() - typeCheckStart) / 1_000_000.0
            val totalTime = (System.nanoTime() - startTime) / 1_000_000.0

            when (result) {
                is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Success -> {
                    val typedModule = result.typedModule
                        ?: throw TypeCheckError("the typecheck pipeline did not emit a TypedModule")
                    // A file some app of its project names as its `path` is that app's program: its entry is held to
                    // the entry rule here as `mez check` of the project holds it. Any other file has no entry.
                    val entryErrors = entryDiagnosticsOf(file, typedModule, result, parsedModule, source)
                    if (entryErrors.isNotEmpty()) {
                        if (jsonMode) {
                            jsonExitWith(absPath, null,
                                parseResult.errors.map { JsonDiagnosticFormatter.fromParseException(it) } +
                                    entryErrors.map { it.json() } + result.warnings.map { JsonDiagnosticFormatter.fromWarning(it) },
                                exitCode = 4)
                        }
                        if (parseResult.errors.isNotEmpty()) println()
                        for ((i, d) in entryErrors.withIndex()) { if (i > 0) println(); println(d.render(source)) }
                        printExplainHint(parseResult.errors.map { it.code } + entryErrors.map { it.code })
                        if (result.warnings.isNotEmpty()) { println(); printWarnings(result.warnings, source) } else println()
                        println(CheckReport.summary(modulesRead(file), CheckReport.Counts(parseResult.errors.size + entryErrors.size, result.warnings.size, result.warnings.size)))
                        exit(if (parseResult.errors.isNotEmpty()) 3 else 4)
                    }
                    if (jsonMode) {
                        if (parseResult.errors.isNotEmpty()) {
                            jsonExitWith(absPath, null,
                                parseResult.errors.map { JsonDiagnosticFormatter.fromParseException(it) } +
                                    result.warnings.map { JsonDiagnosticFormatter.fromWarning(it) },
                                exitCode = 3)
                        }
                        emitJson(JsonDiagnosticFormatter.ok(absPath, null, typedModule, result.warnings))
                        return
                    }
                    if (parseResult.errors.isNotEmpty()) {
                        // Surviving decls typechecked, but parse errors mean
                        // some code is missing. The "aborting due to N
                        // previous parse errors" footer from
                        // ParseErrorFormatter.formatAll already says it;
                        // exit non-zero so callers see a failure.
                        // A file with errors shows its warnings beside them.
                        // A parse error is `--explain`ed as a type error is.
                        printExplainHint(parseResult.errors.map { it.code })
                        println()
                        printWarnings(result.warnings, source)
                        println(CheckReport.summary(modulesRead(file), CheckReport.Counts(parseResult.errors.size, result.warnings.size, result.warnings.size)))
                        exit(3)
                    }
                    printWarnings(result.warnings, source)
                    if (!quiet) {
                        printTypedModuleSummary(typedModule)
                        println()
                        println("Parse: ${String.format("%.1f", parseTime)}ms | Check: ${String.format("%.1f", typeCheckTime)}ms | Total: ${String.format("%.1f", totalTime)}ms")
                    }
                    println(CheckReport.passed(file.path, String.format("%.1f", totalTime)))
                    println(CheckReport.summary(modulesRead(file), CheckReport.Counts(0, result.warnings.size, result.warnings.size)))
                }
                is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Failure -> {
                    if (jsonMode) {
                        val diags = parseResult.errors.map { JsonDiagnosticFormatter.fromParseException(it) } +
                                    result.errors.map { JsonDiagnosticFormatter.fromTypeCheckError(it) } +
                                    result.warnings.map { JsonDiagnosticFormatter.fromWarning(it) }
                        jsonExitWith(absPath, null, diags,
                            exitCode = if (parseResult.errors.isNotEmpty()) 3 else 4)
                    }
                    if (parseResult.errors.isNotEmpty()) println()
                    val files = HashMap<String, String?>()
                    for ((idx, err) in result.errors.withIndex()) {
                        if (idx > 0) println()
                        println(if (err.origin == null) ErrorFormatter.format(err, source) else ErrorFormatter.formatReported(err, source, files))
                    }
                    val total = parseResult.errors.size + result.errors.size
                    if (total > 1) {
                        println()
                        // By kind: an imported module's syntax error is a syntax error, a `use` that fails an import error.
                        val kinds = result.errors.groupingBy { ErrorKind.of(it) }.eachCount().toMutableMap()
                        kinds.merge(ErrorKind.SYNTAX, parseResult.errors.size, Int::plus)
                        println("($total errors: ${ErrorKind.breakdown(kinds)})")
                    }
                    printExplainHint(parseResult.errors.map { it.code } + result.errors.map { it.code })
                    // A file with errors shows its warnings beside them.
                    if (result.warnings.isNotEmpty()) { println(); printWarnings(result.warnings, source) } else println()
                    val errors = parseResult.errors.size + result.errors.size
                    println(CheckReport.summary(modulesRead(file), CheckReport.Counts(errors, result.warnings.size, result.warnings.size)))
                    exit(if (parseResult.errors.isNotEmpty()) 3 else 4)
                }
            }
        } catch (e: TypeCheckError) {
            if (jsonMode) {
                jsonExitWith(absPath, null, JsonDiagnosticFormatter.fromTypeCheckError(e), exitCode = 4)
            }
            println(ErrorFormatter.format(e, source))
            printExplainHint(listOf(e.code))
            exit(4)
        } catch (e: com.mezze.language.typechecker.module.ModuleError) {
            if (jsonMode) {
                jsonExitWith(absPath, null, JsonDiagnosticFormatter.fromModuleError(e), exitCode = 4)
            }
            // Module errors carry their own ErrorCode + hints now; route
            // through the canonical formatter so users see `error[M0801]:`.
            println(ErrorFormatter.formatModuleError(e))
            printExplainHint(listOf(e.code))
            exit(4)
        } catch (e: com.mezze.language.typechecker.ModuleError) {
            // A resolver-side module error that escaped the loader's conversion
            // (e.g. an ambiguous module path thrown straight from resolution) —
            // convert and render it the canonical way, not as a raw exception.
            val converted = com.mezze.language.typechecker.module.ModuleLoader.toModuleError(e)
            if (jsonMode) {
                jsonExitWith(absPath, null, JsonDiagnosticFormatter.fromModuleError(converted), exitCode = 4)
            }
            println(ErrorFormatter.formatModuleError(converted))
            printExplainHint(listOf(converted.code))
            exit(4)
        } catch (e: com.mezze.language.parser.ParseException) {
            if (jsonMode) {
                jsonExitWith(absPath, null, JsonDiagnosticFormatter.fromParseException(e), exitCode = 3)
            }
            // Should be rare now (parseWithRecovery doesn't throw), but
            // keep as a safety net for unrecoverable lex errors.
            println(ParseErrorFormatter.format(e))
            printExplainHint(listOf(e.code))
            exit(3)
        }
    }

    /**
     * The entry rule for [file] checked on its own: for each app of its project (the nearest Mezze.toml above it)
     * whose `path` is this file, that app's declared entry judged. Empty when no app names the file — a module that
     * is no app's program has no entry — or when there is no project.
     */
    private fun entryDiagnosticsOf(
        file: File,
        typedModule: com.mezze.language.typedast.TypedModule,
        result: com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Success,
        parsed: com.mezze.language.parsedast.ParsedModule,
        source: String,
    ): List<EntryPointCheck.Diagnostic> {
        val abs = file.absoluteFile.normalize()
        val root = abs.parentFile?.let { ProjectRoot.discover(it) } ?: return emptyList()
        val apps = try {
            Toml.decodeFromString(MezzeToml.serializer(), File(root, "Mezze.toml").readText()).app.orEmpty()
        } catch (_: Exception) {
            return emptyList()
        }
        val entries = apps.filter { File(root, it.path).absoluteFile.normalize() == abs }.map { it.entry }.distinct()
        if (entries.isEmpty()) return emptyList()
        val decls = typedModule.decls.filterIsInstance<TypedLetDecl>()
        return entries.mapNotNull { entry ->
            EntryPointCheck.entryDiagnostic(decls, entry, result.metadataInReach(), result.allEffectsInReach(),
                result.performerEffects?.byName ?: emptyMap(), parsed = parsed, source = source, projectRoot = root)
        }
    }

    private fun emitJson(result: CheckResultJson) {
        println(JsonDiagnosticFormatter.render(result))
    }

    /**
     * Emit a JSON error envelope for a single error source and exit with
     * [exitCode]. `Nothing` return type tells the compiler this is terminal,
     * eliminating dead-code in catch blocks.
     */
    private fun jsonExitWith(
        file: String?,
        app: String?,
        diagnostic: DiagnosticJson,
        exitCode: Int,
    ): Nothing {
        emitJson(JsonDiagnosticFormatter.errors(file, app, listOf(diagnostic)))
        exit(exitCode)
    }

    /** Bulk variant — for combined parse + type error envelopes. */
    private fun jsonExitWith(
        file: String?,
        app: String?,
        diagnostics: List<DiagnosticJson>,
        exitCode: Int,
    ): Nothing {
        emitJson(JsonDiagnosticFormatter.errors(file, app, diagnostics))
        exit(exitCode)
    }

    private fun printWarnings(warnings: List<com.mezze.language.typechecker.TypeChecker.TypeCheckWarning>, source: String) {
        for (w in warnings) {
            println(com.mezze.language.langservice.printing.ErrorFormatter.formatWarning(w, source))
            println()
        }
    }

    private fun checkPackage(currentDir: File, appName: String?, quiet: Boolean, jsonMode: Boolean, appAll: Boolean = false) {
        // When this check began reading the project: what a record of it vouches for is what was settled by then.
        val began = CheckReplay.now()
        // Local helper for the setup-phase early exits (before we have an app context).
        fun bail(message: String, exitCode: Int): Nothing {
            if (jsonMode) {
                jsonExitWith(file = null, app = appName,
                    diagnostic = DiagnosticJson(Severity.ERROR, message = message),
                    exitCode = exitCode)
            }
            println("Error: $message")
            exit(exitCode)
        }

        // Resolve the project root by walking up to the nearest Mezze.toml, so
        // `mez check` works from any subdirectory and the .mez/ store lands at the
        // root (see ProjectRoot). Falls back to cwd only for the no-project error.
        val root = ProjectRoot.discover(currentDir) ?: currentDir
        // `check` checks: it indexes nothing (that is `mez index`), and opens the
        // project store only to keep what it derives across runs — macro
        // expansions, checked modules — the first time it reads or keeps one.
        // Opening it (SQLite, the native library, schema checks) costs more than
        // checking a small module, so a check that keeps nothing never does.
        val cacheStore = sharedStore ?: lazy {
            com.mezze.language.typechecker.PhaseTiming.phase("app", "store-open") { ProjectStore.open(root, parseCache = false).also { it.deferCheckpoints() } }
        }.also { sharedStore = it }
        // A project that was checked before has a store, and this check will read it: open it beside
        // reading the manifest, not after. (Whoever needs it first waits for the one opening.)
        var storeOpening = false
        fun openStoreAhead() {
            storeOpening = true
            Thread({ try { cacheStore.value } catch (_: Throwable) { /* whoever asks for it meets it again, and says */ } }, "store-open")
                .also { it.isDaemon = true; it.start() }
        }
        val hadStore = com.mezze.language.store.ProjectLayout.storeDir(root).exists()
        // A project checked before has its store opened now, beside everything else: a replay that prints
        // warnings reads them from it, and anything else checks against it. Opening it (the driver, the first
        // connection, the time zone it reads) costs more than the rest of a replay.
        if (hadStore && !jsonMode) openStoreAhead()
        // A check with no store to replay reads the precompiled stdlib (see `preload` below): start
        // reading it now, beside reading the manifest, rather than once that is read. (A project that
        // has one opens it only once the replay below, which does not need it, has not answered.)
        if (!hadStore) com.mezze.language.typechecker.StdlibSnapshotPreload.start()
        // Where the last passing check is recorded: beside the store, read without opening it.
        val records = CheckReplay.FileRecords(root)
        val mezzeToml = File(root, "Mezze.toml")
        if (!mezzeToml.exists()) {
            bail("No Mezze.toml in ${currentDir.absolutePath} or any parent. " +
                "Run 'mez init' to create a project, or 'mez check <file>' for a single file.", 1)
        }

        // The whole configuration, validated before the decode (main already
        // did; a direct call does it here). Problems print with their sources.
        try {
            com.mezze.language.cli.config.ActiveConfig.forProject(root)
        } catch (e: com.mezze.language.cli.config.ConfigError) {
            if (jsonMode) bail(e.message, 1)
            throw e
        }

        val manifest = try {
            Toml.decodeFromString(MezzeToml.serializer(), mezzeToml.readText())
        } catch (e: Exception) {
            bail("Failed to parse Mezze.toml: ${e.message}", 1)
        }

        if (manifest.app == null || manifest.app.isEmpty()) {
            bail("No [[app]] entries in Mezze.toml", 1)
        }

        // `--app-all`: each app is checked, one after another, in Mezze.toml order, and the run fails if any does.
        if (appAll) {
            everyApp = true
            val start = System.nanoTime()
            val failed = ArrayList<String>()
            var worst = 0
            try {
                for (app in manifest.app) {
                    val code = try { checkPackage(currentDir, app.name, quiet, jsonMode); 0 } catch (e: AppDone) { e.code }
                    if (code != 0) failed += app.name
                    worst = maxOf(worst, code)
                }
            } finally {
                everyApp = false
            }
            // JSON is one document an app; a summary line would break a reader of them.
            if (!jsonMode) {
                val n = manifest.app.size
                val passed = n - failed.size
                val ms = String.format("%.1f", (System.nanoTime() - start) / 1_000_000.0)
                val line = "${if (failed.isEmpty()) Glyphs.CHECK else Glyphs.CROSS} Checked $n app${if (n == 1) "" else "s"}: $passed passed" +
                    (if (failed.isEmpty()) "" else ", ${failed.size} failed (${failed.joinToString(", ")})") +
                    " (${ms}ms total)"
                println(if (failed.isEmpty()) CheckReport.Paint.green(line) else CheckReport.Paint.red(line))
            }
            exit(worst)
        }

        // The app `--app` names, or else the first one Mezze.toml lists.
        val appConfig = if (appName != null) {
            manifest.app.find { it.name == appName }
                ?: bail("App '$appName' not found. Available: ${manifest.app.map { it.name }}", 1)
        } else {
            manifest.app.first()
        }
        checkedApps += appConfig.name

        // The last passing check's record, read once: where it names modules' warnings, a replay reads them
        // from the store, so the store is opened now, beside everything else a replay does.
        val recordText = if (jsonMode || !hadStore) null else CheckReplay.text(records, appConfig.name, quiet)
        val appFile = File(root, appConfig.path)
        if (!appFile.exists()) {
            bail("App file not found: ${appFile.absolutePath}", 1)
        }

        val source = appFile.readText()
        // A first check of a program that imports project modules creates the store at once (the stdlib index
        // is copied into it): start while the program is being read. A guess about timing only.
        if (!hadStore && importsProjectModule(source)) openStoreAhead()
        // Project modules that do not import each other are checked at once.
        // MEZZE_CHECK_THREADS=1 checks them one at a time.
        com.mezze.language.typechecker.module.ParallelModuleChecker.threads =
            System.getenv("MEZZE_CHECK_THREADS")?.toIntOrNull() ?: Runtime.getRuntime().availableProcessors()
        com.mezze.language.typechecker.ModuleResolver.cacheStore = cacheStore
        com.mezze.language.typechecker.ModuleResolver.createdStore = if (hadStore) null else cacheStore
        // A check lowers nothing: a module's typed body, once kept, is not held for the rest of the run.
        com.mezze.language.typechecker.module.CheckedModuleCache.releaseBodies = true
        com.mezze.language.typechecker.ModuleResolver.compilerTag = ProjectStore.binaryIdentity
        // `check` ends in exitProcess on most paths; the hook runs on all of them.
        // Once a run, however many apps it checks: they share the store it closes.
        if (!storeHook) Runtime.getRuntime().addShutdownHook(Thread {
            com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-flush") {
                com.mezze.language.typechecker.module.CheckedModuleCache.flush()
                // A source that was not what its record said, whatever the check made of it: the next check reads every file.
                if (com.mezze.language.typechecker.KnownSource.contradicted.isNotEmpty())
                    for (name in checkedApps) CheckReplay.forget(records, name, quiet)
                if (cacheStore.isInitialized()) com.mezze.language.typechecker.PhaseTiming.phase("app", "store-close") { cacheStore.value.close() }
            }
            if (com.mezze.language.typechecker.PhaseTiming.on) com.mezze.language.typechecker.module.CheckedModuleCache.let {
                System.err.println("[timing] bodies released: ${it.bodiesReleased.get()}, read back: ${it.bodiesReloaded.get()}; cutoffs read back: ${it.cutoffsReloaded.get()}")
            }
        })
        storeHook = true

        // Nothing changed since the last check that passed: say so again. Only
        // where a check has kept something before — a one-file program has no
        // store, and checks faster than opening one.
        val manifestText = mezzeToml.readText()
        // A check that is not replayed reads the precompiled stdlib, and has it arriving while the rest of
        // start-up runs. Where a source was written since the store was, a replay is not to be had: start
        // that now, beside opening the store. Where none was, start it only if the replay then fails — a
        // replay that hits is faster without it. A guess about timing only: the replay decides by content.
        var preloaded = false
        fun preload() {
            if (!preloaded) {
                com.mezze.language.typechecker.StdlibSnapshotPreload.start()
                CheckWarmup.start()
            }
            preloaded = true
        }
        // Checking needs types, not IR: lowering is for build and dev. (Set before anything checks, the warm-up included.)
        com.mezze.language.typechecker.Lowering.enabled = false
        // Where the store is, without touching the store class: loading it prepares SQLite's native library, which opening the store does beside this thread.
        val storeWritten = com.mezze.language.store.ProjectLayout.srcFile(root).lastModified()
        // The project's files are looked at once, while the store opens: for this guess, and for the replay.
        val scan = if (jsonMode || storeWritten == 0L) null else CheckReplay.scan(root)
        if (scan == null || scan.touchedSince(storeWritten)) preload()
        // A source written since the last record: no replay, and the check (or the edit check) reads the store.
        if (hadStore && (scan == null || scan.touchedSince(CheckReplay.recordedAt(records, appConfig.name, quiet)))) openStoreAhead()
        // A store this run is only now creating holds no earlier check: asking it waits for it to open.
        com.mezze.language.typechecker.ModuleResolver.preRead = null
        var last: CheckReplay.Last? = null
        if (!jsonMode && hadStore) {
            val replayStart = System.nanoTime()
            last = com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-replay") { CheckReplay.last(records, root, appConfig.name, quiet, manifestText, scan = scan, recordText = recordText) { if (!storeOpening) openStoreAhead() } }
            last?.takeIf { it.changed.isEmpty() }?.let { was ->
                val own = Own.decode(was.own) ?: return@let
                // Every module's warnings as their rows say, read from the store: none there as recorded, and the check runs.
                val warned = if (was.warned.isEmpty()) emptyList() else com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-warnings") {
                    ModuleWarningsOutput.read(cacheStore.value, was.warned)
                } ?: return@let
                val parts = warned.map { ModuleWarningsOutput.part(it, was.warned.getValue(it.path).count, root) } +
                    CheckReport.Part(CheckReport.key(appFile.path, root), warningCount = own.warnings) { own.text.toByteArray(Charsets.UTF_8) }
                printAll(CheckReport.body(parts), own.after)
                val ms = String.format("%.1f", (System.nanoTime() - replayStart) / 1_000_000.0)
                println(CheckReport.passed(appConfig.name, ms))
                println(CheckReport.summary(own.modules, CheckReport.counts(parts)))
                return
            }
            // The check reads the sources the replay just read, as it read them.
            com.mezze.language.typechecker.ModuleResolver.preRead = last?.sources
        }
        if (hadStore && !storeOpening) openStoreAhead()
        preload()
        /** What a passing check printed, kept for [CheckReplay] where there is a store — with the project's modules, for checking an edit. */
        fun remember(output: String, entry: com.mezze.language.parsedast.ParsedModule?, warned: Map<String, CheckReplay.Warned>?) {
            // A store still being opened is waited for: the result is printed, and the modules checked are
            // kept in it before the process ends. Checked on many threads, a project was done before its
            // new store was open, and its first check kept nothing to say again or to check an edit from.
            if (!cacheStore.isInitialized() && !storeOpening) return
            // A module whose warnings are kept nowhere: nothing to say them again from.
            if (warned == null) return CheckReplay.forget(records, appConfig.name, quiet)
            val read = com.mezze.language.typechecker.ModuleResolver.loadedFiles().map { File(it) }
            com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-remember") {
                val rootAbs = root.absoluteFile
                val project = com.mezze.language.typechecker.module.EditCheck.capture(entry = entry) { file ->
                    File(file).absoluteFile.takeIf { it.startsWith(rootAbs) }?.let { CheckReplay.name(root, it) }
                }
                CheckReplay.record(records, root, appConfig.name, quiet, manifestText, read + appFile, output, began,
                    project?.encode(), com.mezze.language.typechecker.ModuleResolver.preRead, last?.stats, scan?.listing, warned)
            }
        }
        val typeChecker = TypeChecker(strictTopLevel = true)
        // Some of the modules the last passing check read have changed, and nothing else has: where each
        // module the change reaches checks and offers what it offered, the program's result is what it was.
        last?.let { was ->
            val project = was.project?.let(com.mezze.language.typechecker.module.EditCheck.Project::decode) ?: return@let
            if (CheckReplay.name(root, appFile) in was.changed) return@let
            val byFile = project.nodes.values.associateBy { it.file }
            val changed = was.changed.map { byFile[it]?.path ?: return@let }.toSet()
            val editStart = System.nanoTime()
            // The warnings of every module that warned, read from the store beside the edit check: those of a
            // module it checks again are replaced by what that check gives. Not there as recorded: the program is checked.
            val keptWarnings = java.util.concurrent.CompletableFuture.supplyAsync {
                if (was.warned.isEmpty()) emptyList() else ModuleWarningsOutput.read(cacheStore.value, was.warned)
            }
            val ownWas = Own.decode(was.own) ?: return@let
            val now = com.mezze.language.typechecker.module.EditCheck.recheck(root.toPath(), project, changed, typeChecker) ?: return@let
            val kept = keptWarnings.join() ?: return@let
            val fresh = ModuleWarningsOutput.of(com.mezze.language.typechecker.module.ModuleTypeChecker.warningsOf(paths = now.rechecked), appFile)
            val refs = HashMap(was.warned)
            refs.keys.removeAll(now.rechecked)
            val freshRefs = ModuleWarningsOutput.refs(fresh)
            freshRefs?.let(refs::putAll)
            // The modules read now: the program and each module of the project as the edit left it.
            val own = Own(CheckReport.moduleCount(now.nodes.values.map { File(it.file).let { f -> if (f.isAbsolute) f else File(root, it.file) } } + appFile), ownWas.warnings, ownWas.text, ownWas.after)
            val parts = kept.filter { it.path !in now.rechecked }.map { ModuleWarningsOutput.part(it, was.warned.getValue(it.path).count, root) } +
                fresh.map { ModuleWarningsOutput.part(it, root) } +
                CheckReport.Part(CheckReport.key(appFile.path, root), warningCount = own.warnings) { own.text.toByteArray(Charsets.UTF_8) }
            printAll(CheckReport.body(parts), own.after)
            val ms = String.format("%.1f", (System.nanoTime() - editStart) / 1_000_000.0)
            println(CheckReport.passed(appConfig.name, ms))
            println(CheckReport.summary(own.modules, CheckReport.counts(parts)))
            com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-remember") {
                if (freshRefs == null) CheckReplay.forget(records, appConfig.name, quiet)
                else CheckReplay.record(records, root, appConfig.name, quiet, manifestText, was.files.values, own.encode(), began, now.encode(), was.sources, was.stats, scan?.listing, refs)
            }
            return
        }

        try {
            val startTime = System.nanoTime()

            val parser = MezzeParser()
            // parseWithRecovery: collect every parse error (synchronizes to
            // next top-level decl) so we can show them all at once and still
            // feed the partial ParsedModule into the typechecker.
            val parseResult = parser.parseWithRecovery(source, file = com.mezze.language.parsedast.SourcePaths.name(appFile.toPath(), root.toPath()))
            val ast = parseResult.module
            val appKey = CheckReport.key(appFile.path, root)

            // Run via the result-returning lower-level API so we can show
            // ALL collected errors (#218), not just the first one — sibling
            // declarations with independent failures used to be hidden.
            val rawResult = com.mezze.language.typechecker.PhaseTiming.phase("app", "check-total") {
                com.mezze.language.langservice.diagnostics.ParseCascades.result(parseResult, typeChecker.checkParsedModule(ast, root.toPath(), enablePrelude = true), source)
            }
            val totalTime = (System.nanoTime() - startTime) / 1_000_000.0
            if (com.mezze.language.typechecker.PhaseTiming.on) {
                val all = com.mezze.language.typechecker.module.ModuleTypeChecker.getAllCachedModules()
                    .filterKeys { !it.startsWith("std::") }.values
                System.err.println("[timing] bodies read: ${all.count { it.bodyRead }} of ${all.size}")
            }
            // The program's own warnings: found beside its errors too, where its text shows them.
            val ownWarnings = when (rawResult) {
                is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Failure -> rawResult.warnings
                is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Success -> rawResult.warnings
            }
            // A parse error is the program's: listed under its file, first.
            val parseParts = parseResult.errors.map { CheckReport.Part(appKey, listOf(ParseErrorFormatter.format(it))) }
            fun ownPart() = CheckReport.Part(appKey, warningCount = ownWarnings.size) { warningsText(ownWarnings, source).toByteArray(Charsets.UTF_8) }

            when (rawResult) {
                is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Failure -> {
                    if (jsonMode) {
                        val diags = parseResult.errors.map { JsonDiagnosticFormatter.fromParseException(it) } +
                                    rawResult.errors.map { JsonDiagnosticFormatter.fromTypeCheckError(it) } +
                                    allWarningsJson(appFile, ownWarnings)
                        jsonExitWith(null, appConfig.name, diags,
                            exitCode = if (parseResult.errors.isNotEmpty()) 3 else 4)
                    }
                    reportErrors(
                        parseParts + errorParts(rawResult.errors, source, appKey, root) + ownPart() + otherWarningParts(appFile, root),
                        modulesRead(appFile), rawResult.errors.map { it.code },
                        exitCode = if (parseResult.errors.isNotEmpty()) 3 else 4,
                    )
                }
                is com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Success -> {
                    if (parseResult.errors.isNotEmpty()) {
                        // Parse errors, though the typecheck succeeded on what parsed: a failure all the same.
                        if (jsonMode) {
                            jsonExitWith(null, appConfig.name,
                                parseResult.errors.map { JsonDiagnosticFormatter.fromParseException(it) } + allWarningsJson(appFile, ownWarnings),
                                exitCode = 3)
                        }
                        reportErrors(parseParts + ownPart() + otherWarningParts(appFile, root), modulesRead(appFile), emptyList(), exitCode = 3)
                    }
                    /* fall through */
                }
            }

            // Convert Success to the TypeCheckOutput shape StorePopulator expects.
            val typeCheckResult = com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-wrap") { TypeCheckRunner.wrapSuccess(
                rawResult as com.mezze.language.typechecker.TypeChecker.TypeCheckResult.Success
            ) }

            // Entry-point acceptability is a CLI rule (EntryPointCheck): the entry
            // must be `{} -> {} <*>` — no user params, `{}` return, and NO unhandled
            // concrete effect (an unhandled effect has no handler at the entry and
            // leaks at runtime). `mez check` enforces the same rule as build/exec/dev,
            // so a leaky entry fails here rather than silently at runtime.
            // A MISSING entry is part of that same rule, and `check` used to skip
            // its whole entry block when the decl was absent. This path is
            // app-only: `check` already bailed above when the manifest has no
            // `[[app]]`, so a library never reaches it.
            val entryName = appConfig.entry
            val decls = typeCheckResult.typedModule?.decls
                ?.filterIsInstance<TypedLetDecl>().orEmpty()
            com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-entry-check") {
                EntryPointCheck.entryDiagnostic(decls, entryName, typeCheckResult.metadataByHash, typeCheckResult.allEffects,
                    typeCheckResult.performerEffects, parsed = ast, projectRoot = root)
            }?.let { d ->
                if (jsonMode) {
                    jsonExitWith(null, appConfig.name,
                        listOf(d.json()) + allWarningsJson(appFile, ownWarnings),
                        exitCode = 4)
                }
                reportErrors(listOf(CheckReport.Part(appKey, listOf(d.render(source).trimEnd()))) + ownPart() + otherWarningParts(appFile, root),
                    modulesRead(appFile), listOf(d.code), exitCode = 4)
            }

            // Every project module's warnings, the program's among them, by file.
            val modules = ModuleWarningsOutput.of(com.mezze.language.typechecker.module.ModuleTypeChecker.warningsOf(), appFile)
            if (jsonMode) {
                val theirs = modules.flatMap { it.warnings }
                emitJson(JsonDiagnosticFormatter.ok(null, appConfig.name, typeCheckResult.typedModule, theirs + rawResult.warnings))
            } else {
                val count = modulesRead(appFile)
                val text = warningsText(rawResult.warnings, source)
                val parts = modules.map { ModuleWarningsOutput.part(it, root) } +
                    CheckReport.Part(appKey, warningCount = rawResult.warnings.size) { text.toByteArray(Charsets.UTF_8) }
                val after = if (quiet) "" else com.mezze.language.typechecker.PhaseTiming.phase("app", "cli-report") { captured {
                    val typedModule = typeCheckResult.typedModule
                    if (typedModule != null) {
                        printTypedModuleSummary(typedModule)
                    }
                    println()
                } }
                printAll(CheckReport.body(parts), after)
                println(CheckReport.passed(appConfig.name, String.format("%.1f", totalTime)))
                println(CheckReport.summary(count, CheckReport.counts(parts)))
                remember(Own(count, rawResult.warnings.size, text, after).encode(), ast, ModuleWarningsOutput.refs(modules))
            }
        } catch (e: TypeCheckError) {
            if (jsonMode) {
                jsonExitWith(null, appConfig.name, JsonDiagnosticFormatter.fromTypeCheckError(e), exitCode = 4)
            }
            reportErrors(listOf(CheckReport.Part(CheckReport.key(appFile.path, root), listOf(ErrorFormatter.format(e, source)))) + otherWarningParts(appFile, root),
                modulesRead(appFile), listOf(e.code), exitCode = 4)
        } catch (e: com.mezze.language.typechecker.module.ModuleError) {
            // A module failed to resolve its imports, which aborted the whole
            // app-entry walk. Rather than stop the project on this one error,
            // fall back to checking every module independently: the broken import
            // is still reported AND the modules that are fine are still
            // typechecked, so one pass shows every module's status.
            checkModulesResiliently(root, appConfig.name, jsonMode)
        } catch (e: com.mezze.language.typechecker.ModuleError) {
            // Same, for a resolver-side error (e.g. an ambiguous path).
            checkModulesResiliently(root, appConfig.name, jsonMode)
        } catch (e: com.mezze.language.parser.ParseException) {
            if (jsonMode) {
                jsonExitWith(null, appConfig.name, JsonDiagnosticFormatter.fromParseException(e), exitCode = 3)
            }
            println(ParseErrorFormatter.format(e))
            printExplainHint(listOf(e.code))
            exit(3)
        }
    }

    /**
     * Resilient project check: typecheck every module under `src/` on its own,
     * so one module's bad import no longer blanks the whole project. Each module
     * is parsed and checked independently; its parse / type / import errors are
     * reported against that module, and the loop carries on to the next. The
     * result is one pass that lists every module's status — the broken ones with
     * their errors, the good ones as passing — instead of stopping at the first.
     *
     * Only reached from the module-error fallback above; the clean app-entry
     * path is unchanged.
     */
    private fun checkModulesResiliently(root: File, appName: String?, jsonMode: Boolean): Nothing {
        val srcDir = File(root, "src")
        val base = if (srcDir.isDirectory) srcDir else root
        val files = base.walkTopDown()
            .onEnter { !it.name.startsWith(".") }
            .filter { it.isFile && it.extension == "mz" }
            .sortedBy { it.path }
            .toList()

        val parser = MezzeParser()
        val jsonDiags = mutableListOf<DiagnosticJson>()
        // Each module's status line, its errors, and its own warnings as printed: those are shown beside its
        // errors, or — when no module has any — every module's; otherwise they are only counted.
        class Status(val line: String, val errors: String, val errorCount: Int, val warnings: String, val warningCount: Int)
        val statuses = ArrayList<Status>()
        var failed = 0
        // Each diagnostic is listed under the module that has it, once: one an
        // import reported only where it points, and only the first time.
        val listed = HashSet<com.mezze.language.typechecker.module.ErrorOrigin>()
        fun pointsInto(e: TypeChecker.TypeCheckError, file: File) = (listOfNotNull(e.loc) + e.related).any {
            try { com.mezze.language.parsedast.SourcePaths.resolve(it.file, root.toPath()).toFile().canonicalFile == file.canonicalFile } catch (_: Exception) { false }
        }

        for (f in files) {
            val rel = f.relativeTo(root).path
            val src = f.readText()
            val parseResult = parser.parseWithRecovery(src, com.mezze.language.parsedast.SourcePaths.name(f.toPath(), root.toPath()))
            val errs = StringBuilder()
            var errCount = 0
            var warnings: List<TypeChecker.TypeCheckWarning> = emptyList()
            try {
                val r = com.mezze.language.langservice.diagnostics.ParseCascades.result(parseResult, TypeChecker(strictTopLevel = true)
                    .checkParsedModule(parseResult.module, root.toPath(), enablePrelude = true), src)
                if (parseResult.errors.isNotEmpty()) {
                    errs.append(ParseErrorFormatter.formatAll(parseResult.errors))
                    errCount += parseResult.errors.size
                    if (jsonMode) jsonDiags += parseResult.errors.map { JsonDiagnosticFormatter.fromParseException(it) }
                }
                warnings = when (r) {
                    is TypeChecker.TypeCheckResult.Failure -> r.warnings
                    is TypeChecker.TypeCheckResult.Success -> r.warnings
                }
                if (jsonMode) jsonDiags += warnings.map { JsonDiagnosticFormatter.fromWarning(it) }
                if (r is TypeChecker.TypeCheckResult.Failure) {
                    val mine = r.errors.filter { e -> e.origin.let { it == null || pointsInto(e, f) && listed.add(it) } }
                    if (mine.isNotEmpty()) errs.append(TypeCheckRunner.formatErrors(r.copy(errors = mine), src))
                    errCount += mine.size
                    if (jsonMode) jsonDiags += mine.map { JsonDiagnosticFormatter.fromTypeCheckError(it) }
                }
            } catch (e: TypeCheckError) {
                errs.append(ErrorFormatter.format(e, src)); errCount++
                if (jsonMode) jsonDiags += JsonDiagnosticFormatter.fromTypeCheckError(e)
            } catch (e: com.mezze.language.typechecker.module.ModuleError) {
                errs.append(ErrorFormatter.formatModuleError(e)); errCount++
                if (jsonMode) jsonDiags += JsonDiagnosticFormatter.fromModuleError(e)
            } catch (e: com.mezze.language.typechecker.ModuleError) {
                val c = com.mezze.language.typechecker.module.ModuleLoader.toModuleError(e)
                errs.append(ErrorFormatter.formatModuleError(c)); errCount++
                if (jsonMode) jsonDiags += JsonDiagnosticFormatter.fromModuleError(c)
            } catch (e: com.mezze.language.parser.ParseException) {
                errs.append(ParseErrorFormatter.format(e)); errCount++
                if (jsonMode) jsonDiags += JsonDiagnosticFormatter.fromParseException(e)
            }

            if (errs.isNotEmpty()) failed++
            statuses += Status(if (errs.isNotEmpty()) "✗ $rel" else "✓ $rel", errs.toString(), maxOf(errCount, if (errs.isNotEmpty()) 1 else 0),
                warningsText(warnings, src), warnings.size)
        }

        if (jsonMode) {
            jsonExitWith(null, appName, jsonDiags, exitCode = if (failed > 0) 4 else 0)
        }
        val out = StringBuilder()
        for (st in statuses) {
            out.append(st.line).append('\n')
            // With errors anywhere, a module's warnings are shown only beside its own errors.
            if (st.errors.isNotEmpty()) out.append(st.errors).append("\n\n")
            if (st.errors.isNotEmpty() || failed == 0) out.append(st.warnings)
        }
        print(out)
        val passed = files.size - failed
        println("\n$passed of ${files.size} modules passed" + if (failed > 0) " · $failed with errors" else "")
        val warnings = statuses.sumOf { it.warningCount }
        println(CheckReport.summary(files.size, CheckReport.Counts(statuses.sumOf { it.errorCount }, warnings,
            if (failed == 0) warnings else statuses.filter { it.errors.isNotEmpty() }.sumOf { it.warningCount })))
        exit(if (failed > 0) 4 else 0)
    }

    private fun printExplainHint(codes: List<com.mezze.language.parsedast.diagnostics.ErrorCode>) {
        val first = codes.firstOrNull { ExplainDocs.hasDoc(it) } ?: return
        println()
        println("For more information about this error, try `mez --explain ${first.display()}`.")
    }

    private fun printTypedModuleSummary(module: com.mezze.language.typedast.TypedModule) {
        val letDecls = module.decls.filterIsInstance<TypedLetDecl>()
        val typeDecls = module.decls.filterIsInstance<TypedTypeDecl>()

        if (typeDecls.isNotEmpty()) {
            for (td in typeDecls) println((if (td.isPublic) "pub " else "") + com.mezze.language.ast.TypeDeclText.of(td))
            println()
        }

        if (module.effectDecls.isNotEmpty()) {
            for (ed in module.effectDecls) println("effect ${ed.name} (${ed.operations.size} ops)")
            println()
        }

        if (module.abilityDecls.isNotEmpty()) {
            for (ad in module.abilityDecls) println("ability ${ad.name} (${ad.operations.size} ops)")
            println()
        }

        for (decl in letDecls) {
            val vis = if (decl.isPublic) "pub " else ""
            val typeStr = com.mezze.language.typechecker.compiler.ConstrainedValues.shown(decl, module)
            println("${vis}${decl.name} : $typeStr")
        }
    }

    private fun sha256(content: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

private val useLine = Regex("""^\s*(?:pub\s+)?use\s+([A-Za-z_][\w:]*)""", RegexOption.MULTILINE)

/** Whether [source] has a `use` of something other than the standard library: a hint, not a parse. */
internal fun importsProjectModule(source: String): Boolean =
    useLine.findAll(source).any { !com.mezze.language.ast.ModulePathConventions.isStdlib(it.groupValues[1]) }
