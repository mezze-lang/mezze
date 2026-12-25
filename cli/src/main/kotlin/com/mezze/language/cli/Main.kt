package com.mezze.language.cli

import com.mezze.language.parser.MezzeParser
import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.Visibility as PVisibility
import com.mezze.language.formatter.Formatter
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.typechecker.*
import com.mezze.language.langservice.printing.ErrorFormatter
import org.graalvm.polyglot.PolyglotException
import com.mezze.language.codebase.SQLiteMezzeStore
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Detect the project root by finding the directory containing the stdlib folder.
 * This allows the mezze CLI to find stdlib modules regardless of where it's run from.
 */
private fun detectProjectRoot(): File? {
    // Strategy 0: Read embedded project root from JAR resource (works when binary is relocated)
    try {
        val resourceStream = object {}.javaClass.classLoader.getResourceAsStream("mezze-project-root.txt")
        if (resourceStream != null) {
            val projectRootPath = resourceStream.bufferedReader().use { it.readText().trim() }
            val projectRoot = File(projectRootPath)

            // Verify the path still exists and has stdlib
            val stdlibDir = File(projectRoot, "stdlib")
            if (stdlibDir.exists() && stdlibDir.isDirectory) {
                return projectRoot
            }
        }
    } catch (e: Exception) {
        // If resource reading fails, try other strategies
    }

    // Strategy 1: Find the location of this class file (Main.class)
    // For installed mezze CLI, this will be in cli/build/install/mezze/lib/...
    // For development, this will be in cli/build/classes/kotlin/main/...
    try {
        // Get the location of the JAR or class files containing this function
        val classLocation = object {}.javaClass.protectionDomain.codeSource.location
        val classFile = File(classLocation.toURI())

        // Navigate upward to find the project root (directory containing stdlib/)
        var current: File? = classFile.parentFile
        while (current != null) {
            val stdlibDir = File(current, "stdlib")
            val isSymlink = Files.isSymbolicLink(stdlibDir.toPath())

            // Only accept non-symlink stdlib directories (skip cli/stdlib -> ../stdlib)
            if (stdlibDir.exists() && stdlibDir.isDirectory && !isSymlink) {
                // Found it! This is the project root
                return current
            }
            current = current.parentFile
        }
    } catch (e: Exception) {
        // If class location detection fails, try other strategies
    }

    // Strategy 2: Check if stdlib exists in current working directory
    val currentDir = File(System.getProperty("user.dir"))
    val stdlibInCurrentDir = File(currentDir, "stdlib")
    if (stdlibInCurrentDir.exists() && stdlibInCurrentDir.isDirectory) {
        return currentDir
    }

    // Strategy 3: Check parent directories of current working directory
    var current: File? = currentDir.parentFile
    while (current != null) {
        val stdlibDir = File(current, "stdlib")
        if (stdlibDir.exists() && stdlibDir.isDirectory) {
            return current
        }
        current = current.parentFile
    }

    // Could not detect project root - return null
    // The user will need to set mezze.project.root manually via JAVA_OPTS
    return null
}

/**
 * The stack every command runs on. Checking and lowering recurse once per level
 * of an expression, and `a + b + c + …` is one level per term: a module summing
 * two hundred calls overflowed the JVM's 1 MB main stack, and passed or failed
 * depending on how deep the checker happened to be when a one-time parse ran.
 */
private const val MAIN_STACK_BYTES = 1L shl 30

/** Commands that take no configuration (see the resolve step in [runMain]). */
private val COMMANDS_WITHOUT_CONFIG = setOf("init", "lsp", "fmt")

/** Commands whose work is mez's own compiling or formatting: they run with the tool options (config.ToolOptions). */
private val COMMANDS_WITH_TOOL_OPTIONS = setOf(
    "check", "dev", "exec", "build", "fmt", "lsp", "index", "search", "doc", "eval", "repl", "sample",
)

fun main(rawArgs: Array<String>) {
    // A type too large to write out in memory is written out as it is printed (LargeTypes): whatever
    // prints a diagnostic, the process's output writes the full type in place of its stand-in.
    System.setOut(java.io.PrintStream(com.mezze.language.ast.LargeTypes.ExpandingStream(System.out), true, Charsets.UTF_8))
    System.setErr(java.io.PrintStream(com.mezze.language.ast.LargeTypes.ExpandingStream(System.err), true, Charsets.UTF_8))
    var failure: Throwable? = null
    val thread = Thread(null, {
        try { runMain(rawArgs) } catch (t: Throwable) { failure = t }
    }, "mez-main", MAIN_STACK_BYTES)
    thread.start()
    thread.join()
    failure?.let { throw it }
}

private fun runMain(rawArgs: Array<String>) {
    // Toolchain proxy: if this binary is running as ~/.mezze/bin/mez, resolve
    // the pinned toolchain and re-exec its own binary (then exit). A no-op for
    // a toolchain's own binary or a dev/JVM launch, so everything below runs
    // exactly as before in those cases. Must be first — before any store /
    // stdlib / project-root setup, which the dispatched binary redoes itself.
    com.mezze.language.cli.toolchain.ProxyDispatch.maybeReexecAndExit(rawArgs)

    // Macros run while code is compiled, by every command that compiles; the
    // interpreter that runs them is found only when one is called.
    com.mezze.language.comptime.Comptime.installer = { com.mezze.language.cli.commands.ComptimeHost.macroEvaluator() }

    // A leading `+<version>` selects the toolchain and is consumed by the proxy
    // when it dispatches. If we reach here we're running in-process instead — a
    // toolchain's own binary, or a proxy-handled `toolchain` command — so drop a
    // leading `+ver` rather than mistake it for the command name.
    val argsAfterProxy = if (rawArgs.firstOrNull()?.let { it.startsWith("+") && it.length > 1 } == true)
        rawArgs.drop(1).toTypedArray() else rawArgs

    // Global verbosity: parse `--verbose`/`-V` (and legacy MEZZE_DEBUG/MEZZE_VERBOSE)
    // once, up front, so the error boundary and child-process output below can
    // decide graceful-message vs. full-trace consistently everywhere. It's a
    // GLOBAL flag valid in any position (`mez --verbose dev`, `mez dev --verbose`),
    // so recognise and strip it from the whole arg list BEFORE the command name
    // is taken — otherwise `mez --verbose <cmd>` mistakes `--verbose` for the
    // command.
    com.mezze.language.cli.CliContext.initFrom(argsAfterProxy)
    val args = argsAfterProxy.filter { it != "--verbose" && it != "-V" }.toTypedArray()

    // Register the SQLite-backed store opener so PrecompiledStdlib can
    // hydrate from `stdlib.sqlite` without reflection. Must happen before
    // any code touches PrecompiledStdlib (its init block calls
    // openStdlibResourceAsStore → MezzeStoreOpener.current()). #168 — the
    // reflective workaround for the `:typechecker` → `:store-sqlite` dep
    // cycle silently failed under native-image and forced compile-from-
    // source on every startup.
    com.mezze.language.store.MezzeStoreOpener.register { file ->
        com.mezze.language.codebase.SQLiteMezzeStore.readOnly(file)
    }

    // Auto-detect and set mezze.project.root if not already set
    // This is mainly for development mode - stdlib is embedded in production native binary
    if (System.getProperty("mezze.project.root") == null) {
        val projectRoot = detectProjectRoot()
        if (projectRoot != null) {
            System.setProperty("mezze.project.root", projectRoot.absolutePath)
        }
    }

    if (args.isEmpty()) {
        showUsage()
        kotlin.system.exitProcess(1)
    }

    val command = args[0]
    val commandArgs = args.drop(1)

    // Handle global flags - only when they are the first argument (no command)
    if (command == "--help" || command == "-h") {
        showHelp()
        return
    }

    if (command == "--version" || command == "-v") {
        showVersion()
        return
    }

    if (command == "--explain") {
        com.mezze.language.cli.commands.ExplainCommand().execute(commandArgs)
        return
    }

    // Handle command-specific help
    if (commandArgs.contains("--help") || commandArgs.contains("-h")) {
        showCommandHelp(command)
        return
    }

    try {
        // Configuration: parse the config flags (any command, any position before
        // `--`), then resolve Mezze.toml + env + flags and validate ALL of it once,
        // before any command does work. Every problem is reported at once.
        // `init` (makes the Mezze.toml; its `--app` is a switch), `lsp` (its
        // projects come from the editor, not the cwd) and `fmt` (formats text)
        // take no configuration.
        // The tool's own options ([tool] options, MEZZE_TOOL_OPTS, --tool-opt) are
        // read by every command that compiles or formats; a native mez applies
        // them by running itself again with them (ToolOptions), before any work.
        val cwd = File(System.getProperty("user.dir"))
        val remainingArgs = if (command in COMMANDS_WITHOUT_CONFIG) {
            val root = com.mezze.language.cli.commands.ProjectRoot.discover(cwd)
            val (toolOptions, rest) = com.mezze.language.cli.config.ToolOptions.resolveAlone(root, System.getenv(), commandArgs)
            if (command in COMMANDS_WITH_TOOL_OPTIONS) {
                com.mezze.language.cli.config.ToolOptions.applyOrContinue(toolOptions, argsAfterProxy.toList())
            }
            rest
        } else {
            val flags = com.mezze.language.cli.config.ConfigFlags.forCommand(
                com.mezze.language.cli.config.ConfigFlags.parse(commandArgs), command)
            val root = com.mezze.language.cli.commands.ProjectRoot.discover(cwd)
            val config = com.mezze.language.cli.config.ActiveConfig.resolve(root, flags, cwd)
            com.mezze.language.cli.config.ActiveConfig.installFromMain(config, flags)
            if (command in COMMANDS_WITH_TOOL_OPTIONS) {
                com.mezze.language.cli.config.ToolOptions.applyOrContinue(config.toolOptions, argsAfterProxy.toList())
            }
            flags.rest
        }
        when (command) {
            "config" -> com.mezze.language.cli.config.ConfigCommand.execute(
                remainingArgs, com.mezze.language.cli.config.ActiveConfig.current!!)
            "check" -> handleCheckCommand(remainingArgs)
            "dev" -> handleDevCommand(remainingArgs)
            "exec" -> handleExecCommand(remainingArgs)
            "build" -> handleBuildCommand(remainingArgs)
            "init" -> handleInitCommand(remainingArgs)
            "index" -> handleIndexCommand(remainingArgs)
            "search" -> handleSearchCommand(remainingArgs)
            "doc" -> handleDocCommand(remainingArgs)
            "eval" -> handleEvalCommand(remainingArgs)
            "repl" -> handleReplCommand(remainingArgs)
            "sample" -> handleSampleCommand(remainingArgs)
            "lsp" -> handleLspCommand(remainingArgs)
            "fmt" -> handleFmtCommand(remainingArgs)
            "toolchain" -> handleToolchainCommand(remainingArgs)
            "doctor" -> com.mezze.language.cli.commands.DoctorCommand().execute()
            "setup" -> handleSetupCommand(remainingArgs)
            "sync" -> handleSyncCommand(remainingArgs)
            "add" -> handleAddCommand(remainingArgs)
            "remove" -> handleRemoveCommand(remainingArgs)
            else -> {
                println("Error: Unknown command: $command")
                println()
                showUsage()
                kotlin.system.exitProcess(1)
            }
        }
    } catch (e: TypeCheckError) {
        printTypeError(e)
        kotlin.system.exitProcess(1)
    } catch (e: com.mezze.language.cli.config.ConfigError) {
        System.err.println(com.mezze.language.cli.config.ConfigReport.render(e.problems))
        kotlin.system.exitProcess(1)
    } catch (e: com.mezze.language.cli.MezzeCliError) {
        printCliError(e)
        kotlin.system.exitProcess(1)
    } catch (e: Exception) {
        printGeneralError(e)
        kotlin.system.exitProcess(1)
    }
}

/**
 * Render the version for human display. Prepends `v` only when the
 * version begins with a digit (semver-style); leaves nightly /
 * dev / branch tags as-is, since `vnightly-...` reads oddly.
 */
private fun displayVersion(): String {
    val v = BuildInfo.VERSION
    return if (v.firstOrNull()?.isDigit() == true) "v$v" else v
}

/**
 * Show main help information
 */
private fun showHelp() {
    println("Mezze Language ${displayVersion()}")
    println("A modern functional programming language with full Truffle support")
    println()
    showUsage()
    println()
    println("PROJECT COMMANDS (requires Mezze.toml):")
    println("  init      Create a new Mezze package")
    println("  dev       Run app — watches files and hot-reloads (--no-watch to run once)")
    println("  build     Build app to a standalone JAR")
    println("  check     Type check the project")
    println("  config    Show every setting and where it came from (`mez config explain <key>`)")
    println("  eval      Evaluate one expression in the app module's scope")
    println("  repl      Interactive session where definitions accumulate")
    println()
    println("EDITOR / FORMATTING:")
    println("  fmt       Format Mezze source code")
    println("  lsp       Start Language Server Protocol server")
    println()
    println("ENVIRONMENT:")
    println("  doctor    Report the JDK/GraalVM mez found + how to set up JIT/native")
    println("  setup     Install or register a GraalVM (mez setup graalvm)")
    println("  toolchain Manage installed mez toolchain versions")
    println()
    println("GLOBAL OPTIONS:")
    println("  -h, --help        Show this help message")
    println("  -v, --version     Show version information")
    println("  -V, --verbose     Show full error traces + diagnostic output")
    println("  --explain <CODE>  Show long-form docs for an error code (e.g. T0201)")
    println()
    println("CONFIGURATION (any command; precedence: flag > env > Mezze.toml > default):")
    println("  --app <name>              Pick an [[app]]")
    println("  --native=quick|full       Native build for `build --native`  MEZZE_NATIVE_BUILD  [[app]] native.build")
    println("  --jvm-opt=<opt>           JVM option (repeatable)    MEZZE_JAVA_OPTS    [[app]] jvm")
    println("  --native-opt=<opt>        native-image option, full  MEZZE_NATIVE_OPTS  [[app]] native.options")
    println("  --engine-opt <k>=<v>      Truffle engine option      MEZZE_ENGINE_OPTS  [[app]] engine")
    println("  --store-dir=<dir>         Project store (.mez)       MEZZE_STORE_DIR    [paths] store")
    println("  --out-dir=<dir>           Build output (.build)      MEZZE_OUT_DIR      [paths] out")
    println("  --deps-dir=<dir>          Dependency cache           MEZZE_DEPS_DIR     [paths] deps")
    println("  --mezze-home=<dir>        mez home (~/.mezze)        MEZZE_HOME         [paths] home")
    println("  `mez config` shows the effective values; `mez config explain <key>` documents one.")
    println()
    println("EXAMPLES:")
    println("  mez init my_app                 # Create an app package")
    println("  cd my_app && mez dev            # Run app, hot-reload on save")
    println("  mez dev --no-watch              # Run once and exit")
    println("  mez build                       # Build app to JAR")
    println()
    println("For command-specific help: mez <command> --help")
}

/**
 * Show version information
 */
private fun showVersion() {
    println("Mezze Language ${displayVersion()} (${BuildInfo.GIT_SHA})")
    // Probe runtime JDK + GraalVM info instead of hardcoding a version
    // that drifts on every distribution bump. java.vm.vendor tends to be
    // "GraalVM Community" / "Oracle GraalVM" / "OpenJDK" + "Inc.";
    // java.vm.version carries the build string like "25.0.2+10-jvmci-b01".
    val vmVendor = System.getProperty("java.vm.vendor") ?: "unknown JVM"
    val vmVersion = System.getProperty("java.vm.version")
        ?: System.getProperty("java.version") ?: "?"
    println("Built with $vmVendor $vmVersion")
    println()
    println("Features:")
    println("  Bidirectional type inference")
    println("  Pattern matching")
    println("  Record types with row polymorphism")
    println("  Variant types")
    println("  Full Truffle polyglot interop")
}

/**
 * Show basic usage
 */
private fun showUsage() {
    println("USAGE:")
    println("  mez <command> [options]")
    println()
    println("COMMANDS:")
    println("  Project:  init, dev, exec, build, check, config")
    println("  Tools:    fmt, lsp, index, search, doc, eval, repl, sample")
    println("  Env:      doctor, toolchain")
    println()
    println("For command-specific help: mez <command> --help")
}

/**
 * Show command-specific help
 */
private fun showCommandHelp(command: String) {
    when (command) {
        "sample" -> {
            println("USAGE: mez sample <function> [--count=N] [--seed=N] [--json] [--depth=N] [--items=N]")
            println()
            println("Generate arguments for a function, run it, and show both. The arguments")
            println("come from the Arbitrary instances the compiler derives, so there is")
            println("nothing to configure — a function's parameter is an ordinary record.")
            println()
            println("The SEED is printed every time, because every run draws different")
            println("values and a sample that surprised you is worthless if you cannot get")
            println("it back. Pass it with --seed to reproduce a run exactly.")
            println()
            println("Output is a TABLE: one row per draw, one column per argument, the")
            println("result last. Several rows show what a function DOES — which arguments")
            println("matter, where the output turns over — where one row only shows what it")
            println("returned once.")
            println()
            println("EXAMPLES:")
            println("  mez sample total                  one row")
            println("  mez sample total --count=10       ten rows, one seeded batch")
            println("  mez sample total --seed=258868    reproduce an earlier run exactly")
            println("  mez sample total --json           the rows as data")
            println()
            println("A function with an undischarged effect is refused rather than run:")
            println("Mezze defers such a call, so it would return a suspended computation")
            println("that renders as something plausible. Handle the effect inside the")
            println("function, or sample one that already does.")
        }

        "eval" -> {
            println("USAGE: mez eval '<expression>' [--type] [--json] [--depth=N] [--items=N] [--timeout=SECONDS]")
            println()
            println("Evaluate one expression in your app module's scope and print its VALUE.")
            println("Unlike `mez exec`, which runs a program and gives you its console output,")
            println("this gives you the result. Every import and top-level declaration in the")
            println("app module is in scope.")
            println()
            println("EXAMPLES:")
            println("  mez eval '1 + 2'")
            println("  mez eval 'greet { name = \"world\" }'   call your own function")
            println("  mez eval '[1, 2, 3]' --type            show the type too")
            println("  mez eval 'big_value' --depth=2         stop descending at depth 2")
            println("  mez eval 'config' --json               the value as a structured tree")
            println()
            println("Evaluates the code as SAVED on disk. Definitions do not accumulate between runs.")
        }
        "repl" -> {
            println("USAGE: mez repl [--depth=N] [--items=N] [--timeout=SECONDS]")
            println()
            println("An interactive session in your app module's scope. Unlike `mez eval`,")
            println("definitions ACCUMULATE: a `let`/`type`/`effect`/`ability`/`impl` you enter")
            println("stays in scope for later lines, and redefining a name shadows the earlier")
            println("one. An expression is evaluated and its value and type are printed.")
            println()
            println("It attaches to a running `mez dev` when there is one — the project's own")
            println("warm runtime, no JDK of its own needed — and otherwise starts a private")
            println("runtime for the session.")
            println()
            println("COMMANDS (inside the REPL):")
            println("  :type <expr>   the expression's type, without evaluating it")
            println("  :scope         the imports and definitions in scope")
            println("  :reset         forget every definition")
            println("  :quit          leave (same as Ctrl-D)")
        }
        "doc" -> {
            println("USAGE: mez doc <name> [--json]")
            println()
            println("Everything the index knows about one declaration: signature, doc comment,")
            println("metadata, effects (declared AND transitively reached), ability impls,")
            println("callers, callees and references.")
            println()
            println("EXAMPLES:")
            println("  mez doc fold")
            println("  mez doc 'std::collections::seq::size'   qualify an ambiguous name")
            println("  mez doc Ord                             an ability, with its impls")
            println("  mez doc Log --json                      machine-readable")
            println()
            println("Reads the index — run `mez check` or `mez index` first.")
        }
        "search" -> {
            println("USAGE: mez search '<type>' [--limit=N] [--json]")
            println()
            println("Find declarations by TYPE rather than by name — useful when you know")
            println("the shape of what you want but not what this codebase called it.")
            println()
            println("EXAMPLES:")
            println("  mez search '{ x: Int, y: Int } -> Int'    an exact shape")
            println("  mez search '{ x: \'a } -> \'a'             anything shaped like identity")
            println("  mez search '{ xs: [\'a] } -> Int'          a sequence in, a count out")
            println("  mez search '{ msg: Str } -> {} <Log>'     something that logs")
            println()
            println("OPTIONS:")
            println("  --limit=N    Maximum matches to show (default 25)")
            println("  --json       Machine-readable output, with file and line per match")
            println()
            println("A type variable means \"I do not care what this is\". Matches are ranked:")
            println("exact first, then signatures more general than the query.")
            println()
            println("Reads the index — run `mez check` or `mez index` first.")
        }
        "check" -> {
            println("USAGE: mezze check [options] [file]")
            println()
            println("Type check Mezze source code")
            println()
            println("MODES:")
            println("  mezze check <file>          Check file + all imports")
            println("  mezze check                 Check the first app in Mezze.toml")
            println("  mezze check --app <name>    Check specific app from Mezze.toml")
            println("  mezze check --app-all       Check every app in Mezze.toml, one after another")
            println()
            println("OPTIONS:")
            println("  --types            Also print every declaration's type")
            println("  --app <name>       Check specific app from Mezze.toml")
            println("  --app-all          Check every app; fails if any does (not with --app)")
            println("  --json             Emit machine-readable JSON instead of text")
            println("  -h, --help         Show this help message")
            println()
            println("JSON LOCATIONS:")
            println("  Lines and columns count from 1; a column counts UTF-16 code units (a tab is 1).")
            println("  A diagnostic's `location` ends at endLine:endCol INCLUSIVE: its last character.")
            println("  A fix's `edits` replace start..end with `newText`, end EXCLUSIVE (start == end inserts).")
            println("  The output's `positions` field says the same.")
            println()
            println("EXAMPLES:")
            println("  mezze check src/app.mz       # Check file + imports")
            println("  mezze check --types app.mz   # Also print the types")
            println("  mezze check                    # Check package app")
            println("  mezze check --app server       # Check specific app")
            println("  mezze check --app-all          # Check every app (CI)")
            println("  mezze check --json app.mz      # JSON output for CI/tooling")
        }
        
        "init" -> {
            println("USAGE: mez init <name>|. [options]")
            println()
            println("Create a new Mezze package. `<name>` makes a new folder;")
            println("`.` initialises the current directory in place (for an existing")
            println("repo — appends to an existing .gitignore, refuses if Mezze.toml exists).")
            println()
            println("OPTIONS:")
            println("  --lib              Create a library package")
            println("  --app              Create an app package (default)")
            println("  --lib --app        Create both library and app")
            println("  -h, --help         Show this help message")
            println()
            println("EXAMPLES:")
            println("  mez init my_app                  # Create app in a new folder")
            println("  mez init .                       # Initialise the current directory")
            println("  mez init my_lib --lib            # Create library")
            println("  mez init my_pkg --lib --app      # Create both")
            println()
        }

        "dev" -> {
            println("USAGE: mez dev [options]")
            println()
            println("Run the app defined in Mezze.toml.")
            println()
            println("Default mode is watch: compile, execute, then watch source files and")
            println("hot-reload on save. Press 'r' to re-run, 'q' to quit, 'h' for help.")
            println()
            println("MODES:")
            println("  --no-watch, --nw   Run once and exit (skip the file watcher).")
            println("  --app <name>       Pick a specific [[app]] entry.")
            println()
            println("DEBUG / PROFILE:")
            println("  --inspect          Attach Chrome DevTools / VS Code debugger.")
            println("  --inspect-brk      Same as --inspect, but breaks before main.")
            println("  --profile          CPU sampler → .mez/profile/mezze-profile.txt")
            println("  --coverage         Line coverage → .mez/profile/mezze-coverage.txt")
            println("  --allocations      Allocation tracer (records, seqs, variants) → .mez/profile/mezze-allocations.txt")
            println("  --trace-jit        Trace Graal compilation + deopts to stderr.")
            println("  --insight=<file>   Attach a GraalVM Insight JS probe.")
            println()
            println("OTHER:")
            println("  -h, --help         Show this help message")
            println()
            println("EXAMPLES:")
            println("  mez dev                              # Watch + hot-reload")
            println("  mez dev --no-watch                   # Run once and exit")
            println("  mez dev --profile --no-watch         # Profile a single run")
            println("  mez dev --insight=trace.js           # Run with a JS probe")
            println("  mez dev --app server                 # Run a specific app")
            println()
        }

        "exec" -> {
            println("USAGE: mez exec [--app <name> | <file.mz>] [-- <program args>]")
            println()
            println("Run the project's app once with the JIT-on Truffle engine, then exit.")
            println()
            println("Same fast execution path as 'mez dev' (load → typecheck → lower → run),")
            println("but without the file watcher and without writing any artifacts to disk.")
            println()
            println("WHAT RUNS:")
            println("  mez exec               Run the first [[app]] in Mezze.toml")
            println("  mez exec --app <name>  Run the [[app]] with that name")
            println("  mez exec <file.mz>     Run one file on its own (entry `main`), no Mezze.toml needed")
            println()
            println("OTHER:")
            println("  -- <args>              Pass the rest to the program")
            println("  -h, --help             Show this help message")
            println()
            println("EXAMPLES:")
            println("  mez exec                     # Run the default app")
            println("  mez exec --app server        # Run the 'server' app")
            println("  mez exec scripts/seed.mz     # Run a script")
            println("  mez exec --app cli -- --verbose  # Arguments for the program")
        }

        "build" -> {
            println("USAGE: mez build [options]")
            println()
            println("Compile the app defined in Mezze.toml to a standalone JAR.")
            println()
            println("OPTIONS:")
            println("  --app <name>       Build a specific app by name (default: the first [[app]])")
            println("  --app-all          Build every app, one after another (not with --app)")
            println("  --out-dir <path>   Write artifacts to <path> instead of .build/")
            println("  --native, -n       Also produce a native binary ([[app]] native.build, else quick)")
            println("  --native=quick     Your app on the standard prebuilt runtime; rebuilds in seconds")
            println("  --native=full      native-image builds a runtime just for this app (~77 s); takes")
            println("                     native options, can be stripped and code-signed normally.")
            println("                     Both run at the same speed.")
            println("  --jvm-opt=<opt>    JVM option baked into the launcher (repeatable)")
            println("  --native-opt=<opt> native-image option for a full build (repeatable)")
            println("  --engine-opt k=v   Truffle engine option baked into the app (repeatable)")
            println("  -h, --help         Show this help message")
            println()
            println("EXAMPLES:")
            println("  mez build                      # Build default app to .build/")
            println("  mez build --app server         # Build a specific app")
            println("  mez build --app-all            # Build every app")
            println("  mez build --out-dir dist       # Write to dist/ instead")
            println("  mez build --native             # Also build a native binary (quick)")
            println("  mez build --native=full        # A native binary with its own runtime")
            println()
            println("FLAGS:")
            println("  --verbose, -V           Stream native-image output live + show full")
            println("                         error traces (default: capture, dump on failure)")
            println()
            println("ENV VARS:")
            println("  MEZZE_NATIVE_VERBOSE=1  Alias for --verbose (native-image output)")
            println("  MEZZE_NATIVE_BUILD=full Native build when --native names none")
            println()
            println("OUTPUT DIR (precedence: --out-dir > MEZZE_OUT_DIR > [paths] out > .build/):")
            println("  Single app:    <out>/<package-name>.jar + launcher")
            println("  Multiple apps: <out>/<app-name>/<app-name>.jar + launcher")
            println()
        }

        "config" -> {
            println("USAGE: mez config [--app <name>] | mez config explain <key>")
            println()
            println("Show every effective setting and where it came from: default,")
            println("Mezze.toml:<line>, env <NAME> or flag <--flag>. Precedence, highest")
            println("first: flag > env > Mezze.toml > default.")
            println()
            println("  mez config                  every setting")
            println("  mez config --app server     one app's settings")
            println("  mez config explain <key>    what a key does, its default, an example")
            println()
            println("KEYS: " + com.mezze.language.cli.config.ConfigCommand.KEYS.joinToString(", ") { it.key })
        }

        "lsp" -> {
            println("USAGE: mezze lsp [options]")
            println()
            println("Start the Mezze Language Server Protocol server")
            println()
            println("The server communicates via stdin/stdout using the Language Server Protocol.")
            println("This is primarily used by editor extensions (VS Code, Neovim, etc.).")
            println()
            println("OPTIONS:")
            println("  --stdio            Use stdio for communication (default)")
            println("  -v, --version      Print version and exit")
            println("  -h, --help         Show this help message")
            println("  --logs             Print where the server writes its log, and the newest one")
            println()
            println("The server keeps a log of every run (crashes, how it ended, a heartbeat) in")
            println("~/.mezze/logs/lsp, the newest 10. Set MEZZE_LSP_LOG_DIR to move it, or")
            println("MEZZE_LSP_LOG=off to turn it off.")
            println()
            println("FEATURES:")
            println("  - Diagnostics (parse errors, type errors)")
            println("  - Hover (show types on hover)")
            println("  - Go to definition")
            println("  - Find references")
            println("  - Code completion")
            println("  - Document symbols (outline)")
            println()
            println("EDITOR INTEGRATION:")
            println("  VS Code:  Install the Mezze extension")
            println("  Neovim:   Configure LSP client to run 'mezze lsp'")
            println()
        }

        "fmt" -> {
            println("USAGE: mezze fmt [options] [files...]")
            println()
            println("Format Mezze source code")
            println()
            println("Formats .mz files in a consistent style. Without arguments, formats")
            println("all .mz files in the current directory recursively.")
            println()
            println("OPTIONS:")
            println("  --check            Check formatting without modifying files")
            println("                     Exits with code 1 if files need formatting")
            println("  -h, --help         Show this help message")
            println()
            println("EXAMPLES:")
            println("  mezze fmt                        # Format all .mz files in current dir")
            println("  mezze fmt src/                   # Format all .mz files in src/")
            println("  mezze fmt app.mz lib.mz          # Format specific files")
            println("  mezze fmt --check                # Check if files are formatted")
            println("  mezze fmt --check src/app.mz     # Check specific file")
            println()
            println("STYLE:")
            println("  - Tabs for indentation (2-space width for line calculation)")
            println("  - 100 character max line length")
            println("  - Spaces around binary operators (x + y)")
            println("  - No spaces in empty records/arrays ({}, [])")
            println("  - Trailing newline at end of file")
            println()
        }

        "doctor" -> {
            println("USAGE: mez doctor")
            println()
            println("Report the JDK/GraalVM mez found, whether JIT + native-image are")
            println("available, and — if degraded — how to set up GraalVM your way.")
            println("Installs nothing. See also: mez setup graalvm.")
        }

        "setup" -> {
            // Delegate to the setup handler's own help text (single source).
            handleSetupCommand(emptyList())
        }

        else -> {
            println("Error: Unknown command: $command")
            println()
            showUsage()
        }
    }
}

private fun handleCheckCommand(args: List<String>) {
    com.mezze.language.cli.commands.CheckCommand().execute(args)
}

private fun handleIndexCommand(args: List<String>) {
    com.mezze.language.cli.commands.IndexCommand().execute(args)
}

private fun handleSearchCommand(args: List<String>) {
    com.mezze.language.cli.commands.SearchCommand().execute(args)
}

private fun handleEvalCommand(args: List<String>) {
    com.mezze.language.cli.commands.EvalCommand().execute(args)
}

private fun handleReplCommand(args: List<String>) {
    com.mezze.language.cli.commands.ReplCommand().execute(args)
}

private fun handleSampleCommand(args: List<String>) {
    com.mezze.language.cli.commands.SampleCommand().execute(args)
}

private fun handleDocCommand(args: List<String>) {
    com.mezze.language.cli.commands.DocCommand().execute(args)
}

private fun handleToolchainCommand(args: List<String>) {
    com.mezze.language.cli.toolchain.ToolchainCommand().execute(args)
}

private fun handleSetupCommand(args: List<String>) {
    when (args.firstOrNull()) {
        "graalvm" -> com.mezze.language.cli.commands.SetupGraalvmCommand().execute(args.drop(1))
        null, "--help", "-h" -> {
            println("USAGE: mez setup <target> [options]")
            println()
            println("TARGETS:")
            println("  graalvm    Install or register a GraalVM for JIT + native builds")
            println()
            println("mez setup graalvm:")
            println("  (default)         download GraalVM CE for this OS/arch → ~/.mezze/graalvm/<line>")
            println("  --path <dir>      register a GraalVM you already have (prints MEZZE_GRAALVM_HOME)")
            println("  --url <url>       download from an explicit tarball URL (mirror / air-gapped)")
            println("  --line <x.y>      GraalVM line to fetch (default: what this mez bundles)")
            println()
            println("mez never installs a GraalVM on its own — this command is opt-in.")
            println("See `mez doctor` for what's currently detected.")
        }
        else -> throw com.mezze.language.cli.MezzeCliError(
            "unknown setup target '${args.first()}'",
            hint = "try `mez setup graalvm` (see `mez setup --help`)",
        )
    }
}

private fun handleSyncCommand(args: List<String>) {
    val code = com.mezze.language.cli.commands.SyncCommand().execute(args)
    if (code != 0) kotlin.system.exitProcess(code)
}

private fun handleAddCommand(args: List<String>) {
    com.mezze.language.cli.commands.AddCommand().executeAdd(args)
}

private fun handleRemoveCommand(args: List<String>) {
    com.mezze.language.cli.commands.AddCommand().executeRemove(args)
}

private fun readStdin(): String {
    val lines = mutableListOf<String>()
    var line = readLine()
    while (line != null) {
        lines.add(line)
        line = readLine()
    }
    return lines.joinToString("\n")
}



private fun prettyPrintParsedModule(module: ParsedModule): String {
    val sb = StringBuilder()
    sb.appendLine("Module: ${module.path}")
    sb.appendLine("${module.decls.size} declarations:")
    module.decls.forEachIndexed { index, decl ->
        sb.appendLine("  ${index + 1}. ${prettyPrintParsedDecl(decl)}")
    }
    return sb.toString()
}

private fun prettyPrintParsedDecl(decl: ParsedDecl): String {
    val vis = if (decl.visibility == PVisibility.PUBLIC) "pub " else ""
    return when (decl) {
        is ParsedLetDecl -> {
            val name = if (decl.isSimpleBinding) decl.variableName else "<pattern>"
            val typeAnn = decl.typeAnnotation?.let { ": ${prettyPrintParsedType(it)}" } ?: ""
            "${vis}let $name$typeAnn = ${prettyPrintParsedExpr(decl.value)}"
        }
        is ParsedTypeDecl -> "${vis}type ${decl.name} = ${prettyPrintParsedTypeDef(decl.definition)}"
        is ParsedAbilityDecl -> "${vis}ability ${decl.name} (${decl.operations.size} ops)"
        is ParsedImplAbilityDecl -> {
            val target = when (val t = decl.target) {
                is ParsedImplTarget.Named -> "impl ${t.ability.localName}"
                is ParsedImplTarget.Inherent -> "impl (inherent)"
            }
            "$target (${decl.operations.size} ops)"
        }
        is ParsedEffectDecl -> "${vis}effect ${decl.name} (${decl.operations.size} ops)"
        is ParsedPerformerDecl -> "impl ${decl.effect.localName} for ${decl.performerName} (${decl.operations.size} ops)"
        is ParsedUseDecl -> "use ${prettyPrintUsePath(decl.path)}"
        is ParsedPubUseDecl -> "pub use ${prettyPrintUsePath(decl.path)}"
        is ParsedTopLevelExpr -> prettyPrintParsedExpr(decl.expression)
    }
}

private fun prettyPrintParsedExpr(expr: ParsedExpr): String {
    return when (expr) {
        is ParsedIntLit -> expr.digits()
        is ParsedNatLit -> "${expr.digits()}n"
        is ParsedFloatLit -> expr.value.toString()
        is ParsedFracLit -> "${expr.numDigits()}//${expr.denDigits()}"
        is ParsedStringLit -> {
            val content = expr.parts.joinToString("") { part ->
                when (part) {
                    is ParsedStringPart.Literal -> part.value
                    is ParsedStringPart.Interpolation -> "\$(${prettyPrintParsedExpr(part.expr)})"
                }
            }
            "\"$content\""
        }
        is ParsedCharLit -> "'${expr.value}'"
        is ParsedIdentifier -> {
            if (expr.qualifier != null) "${expr.qualifier}::${expr.localName}"
            else expr.localName
        }
        is ParsedLambda -> {
            val params = when (val p = expr.params) {
                is ParsedLambdaParams.Typed -> "{ ${p.fields.joinToString(", ") { "${it.name}: ${prettyPrintParsedType(it.type)}" }} }"
                is ParsedLambdaParams.Untyped -> "{ ${p.names.joinToString(", ")} }"
            }
            "$params -> ${prettyPrintParsedExpr(expr.body)}"
        }
        is ParsedFunctionCall -> "${prettyPrintParsedExpr(expr.function)} ${prettyPrintParsedExpr(expr.arguments)}"
        is ParsedRecordLit -> {
            val entries = expr.entries.joinToString(", ") { entry ->
                when (entry) {
                    is ParsedRecordEntry.Field -> {
                        if (entry.value != null) "${entry.name} = ${prettyPrintParsedExpr(entry.value!!)}"
                        else entry.name
                    }
                    is ParsedRecordEntry.Spread -> "...${prettyPrintParsedExpr(entry.expr)}"
                }
            }
            "{ $entries }"
        }
        is ParsedMemberAccess -> "${prettyPrintParsedExpr(expr.receiver)}.${expr.member}"
        is ParsedVariantConstruct -> {
            if (expr.value != null) "${expr.constructor} ${prettyPrintParsedExpr(expr.value!!)}"
            else expr.constructor
        }
        is ParsedNewtypeConstruct -> "${expr.typeName}.(${prettyPrintParsedExpr(expr.value)})"
        is ParsedIf -> "if ${prettyPrintParsedExpr(expr.condition)} then ${prettyPrintParsedExpr(expr.thenBranch)} else ${prettyPrintParsedExpr(expr.elseBranch)}"
        is ParsedMatch -> "match ${prettyPrintParsedExpr(expr.scrutinee)} is ..."
        is ParsedDo -> "do ... ${prettyPrintParsedExpr(expr.result)}"
        is ParsedQuote -> "`( … )"
        is ParsedMacroCall -> "${prettyPrintParsedExpr(expr.macro)}!(${expr.input})"
        is ParsedSeqLit -> "[${expr.elements.size} elements]"
        is ParsedPerform -> "perform ... in ${prettyPrintParsedExpr(expr.body)}"
        is ParsedEffectCall -> "${expr.operation} ${prettyPrintParsedExpr(expr.arguments)}"
        is ParsedPipe -> "${prettyPrintParsedExpr(expr.left)} |> ${prettyPrintParsedExpr(expr.right)}"
        is ParsedPipePlaceholder -> "@"
        is ParsedParens -> "(${prettyPrintParsedExpr(expr.expr)})"
        is ParsedBinaryOp -> "${prettyPrintParsedExpr(expr.left)} ${expr.op.symbol} ${prettyPrintParsedExpr(expr.right)}"
    }
}

private fun prettyPrintParsedType(type: ParsedTypeAnnotation): String {
    return when (type) {
        is ParsedNamedType -> type.name
        is ParsedQualifiedType -> "${type.modulePath.joinToString("::")}::${type.typeName}"
        is ParsedTypeApp -> "${type.constructor} ${type.args.joinToString(" ") { prettyPrintParsedType(it) }}"
        is ParsedRecordType -> "{ ${type.entries.joinToString(", ") { "${it.name}: ${prettyPrintParsedType(it.type)}" }} }"
        is ParsedVariantType -> "| ${type.constructors.joinToString(", ") { it.name }} |"
        is ParsedFunctionType -> "${prettyPrintParsedType(type.paramType)} -> ${prettyPrintParsedType(type.returnType)}"
        is ParsedSeqType -> "[${prettyPrintParsedType(type.elementType)}]"
    }
}

private fun prettyPrintParsedTypeDef(def: ParsedTypeDef): String {
    return when (def) {
        is ParsedRecordDef -> "{ ${def.fields.joinToString(", ") { "${it.name}: ${prettyPrintParsedType(it.type)}" }} }"
        is ParsedVariantDef -> "| ${def.constructors.joinToString(", ") { it.name }} |"
        is ParsedNewtypeDef -> "${def.constructor} ${prettyPrintParsedType(def.wrappedType)}"
        is ParsedTypeAliasDef -> prettyPrintParsedType(def.aliasedType)
    }
}

private fun prettyPrintUsePath(path: ParsedUsePath): String {
    return when (path) {
        is ParsedUsePath.Module -> path.path.toString()
        is ParsedUsePath.Selective -> "${path.modulePath}::{${path.items.joinToString(", ") { it.alias?.let { a -> "${it.name} as $a" } ?: it.name }}}"
    }
}

private fun printTypedModuleSuccess(module: com.mezze.language.typedast.TypedModule) {
    println("Type check passed")
    println("-".repeat(50))

    // Print types
    val typeDecls = module.decls.filterIsInstance<com.mezze.language.typedast.TypedTypeDecl>()
    if (typeDecls.isNotEmpty()) {
        for (td in typeDecls) {
            println("type ${td.name}")
        }
        println()
    }

    // Print effects
    if (module.effectDecls.isNotEmpty()) {
        for (ed in module.effectDecls) {
            println("effect ${ed.name} (${ed.operations.size} operations)")
        }
        println()
    }

    // Print abilities
    if (module.abilityDecls.isNotEmpty()) {
        for (ad in module.abilityDecls) {
            println("ability ${ad.name} (${ad.operations.size} operations)")
        }
        println()
    }

    // Print exports
    if (module.exports.isNotEmpty()) {
        println("Exports:")
        for ((name, entry) in module.exports) {
            val kindStr = entry.kind.name.lowercase()
            val typeStr = prettyPrintType(entry.type)
            println("  $name : $typeStr  [$kindStr]")
        }
    }

    // Print let bindings with types
    val letDecls = module.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
    if (letDecls.isNotEmpty()) {
        println()
        for (decl in letDecls) {
            val vis = if (decl.isPublic) "pub " else ""
            val typeStr = com.mezze.language.typechecker.compiler.ConstrainedValues.shown(decl, module)
            val hashStr = decl.hash.hex.take(8)
            println("${vis}${decl.name} : $typeStr  [#$hashStr]")
        }
    }
}

private fun handleDevCommand(args: List<String>) {
    com.mezze.language.cli.commands.DevCommand().execute(args)
}

private fun handleExecCommand(args: List<String>) {
    com.mezze.language.cli.commands.ExecCommand().execute(args)
}

private fun handleBuildCommand(args: List<String>) {
    val appAll = com.mezze.language.cli.config.ConfigFlags.APP_ALL
    if (appAll !in args) return com.mezze.language.cli.commands.BuildCommand().execute(args)
    // Every app in Mezze.toml order, each as `--app <name>` builds it. A build that fails ends the run there.
    val apps = com.mezze.language.cli.config.ActiveConfig.current?.apps.orEmpty().map { it.name.value }
    val rest = args.filter { it != appAll }
    // No apps (no Mezze.toml, or none in it): the one build says why.
    if (apps.isEmpty()) return com.mezze.language.cli.commands.BuildCommand().execute(rest)
    for (name in apps) com.mezze.language.cli.commands.BuildCommand().execute(rest + "--app=$name")
    println("Built ${apps.size} app${if (apps.size == 1) "" else "s"}: ${apps.joinToString(", ")}")
}

/**
 * Package management command handlers
 */
private fun handleInitCommand(args: List<String>) {
    com.mezze.language.cli.commands.InitCommand().execute(args)
}

// AddCommand / SyncCommand classes remain in tree — re-wire here when the
// dependency-resolution backend (#108) lands: deps.sqlite + Mezze.lock +
// pipeline reads from mezze_packages/.

/**
 * Start the Language Server Protocol server
 */
private fun handleLspCommand(args: List<String>) {
    // Handle version flag
    if (args.contains("--version") || args.contains("-v")) {
        println("Mezze Language Server ${displayVersion()}")
        return
    }

    if (args.contains("--logs")) {
        val dir = com.mezze.language.lsp.ServerLog.defaultDir()
        println("Language server logs: $dir")
        println("Newest: ${com.mezze.language.lsp.ServerLog.latest(dir) ?: "none yet"}")
        return
    }

    // Start the LSP server (communicates via stdin/stdout). Pass
    // BuildInfo.VERSION so the version reported via LSP `initialize`'s
    // ServerInfo matches `mez --version`.
    // A log of its own on disk: an editor shows a server's stderr only sometimes, and not at all once it is gone.
    // Each project the editor opens keeps its store where its configuration
    // (`[paths] store`, MEZZE_STORE_DIR) puts it: the store `mez check` uses.
    com.mezze.language.cli.config.ActiveConfig.installPerProjectStore()
    val log = com.mezze.language.lsp.ServerLog.openDefault()
    log?.install(BuildInfo.VERSION, args)
    com.mezze.language.lsp.startServer(System.`in`, System.out, BuildInfo.VERSION, log)
}

/**
 * Format Mezze source code
 */
private fun handleFmtCommand(args: List<String>) {
    val checkOnly = args.contains("--check")
    val fileArgs = args.filter { !it.startsWith("-") }

    // Collect files to format
    val filesToFormat = mutableListOf<File>()

    if (fileArgs.isEmpty()) {
        // Format all .mz files in current directory recursively
        val currentDir = File(System.getProperty("user.dir"))
        collectMezzeFiles(currentDir, filesToFormat)
    } else {
        // Format specified files/directories
        for (arg in fileArgs) {
            val file = File(arg)
            if (!file.exists()) {
                println("Error: File not found: $arg")
                kotlin.system.exitProcess(1)
            }
            if (file.isDirectory) {
                collectMezzeFiles(file, filesToFormat)
            } else if (file.extension == "mz") {
                filesToFormat.add(file)
            } else {
                println("Warning: Skipping non-.mz file: $arg")
            }
        }
    }

    if (filesToFormat.isEmpty()) {
        println("No .mz files found")
        return
    }

    val formatter = Formatter()
    var unformattedCount = 0
    var formattedCount = 0
    var errorCount = 0

    for (file in filesToFormat) {
        try {
            val source = file.readText()
            val formatted = formatter.format(source)

            if (source != formatted) {
                unformattedCount++
                if (checkOnly) {
                    println("Would format: ${file.path}")
                } else {
                    file.writeText(formatted)
                    println("Formatted: ${file.path}")
                    formattedCount++
                }
            }
        } catch (e: Exception) {
            errorCount++
            // A file that does not parse is never written: printing it from what parsed would
            // drop the broken text. Say every syntax error, as `mez check` does.
            val syntax = runCatching { MezzeParser().parseWithRecovery(file.readText(), file = file.path).errors }.getOrDefault(emptyList())
            if (syntax.isNotEmpty()) {
                println(com.mezze.language.langservice.printing.ParseErrorFormatter.formatAll(syntax))
                println("Not formatted: ${file.path} has syntax errors; it was left as it is")
            } else {
                println("Error formatting ${file.path}: ${e.message}")
            }
        }
    }
    val readable = filesToFormat.size - errorCount

    // Print summary
    println()
    if (checkOnly) {
        if (unformattedCount > 0) {
            println("$unformattedCount file(s) need formatting")
            kotlin.system.exitProcess(1)
        } else {
            if (errorCount == 0) println("All ${filesToFormat.size} file(s) are formatted correctly") else if (readable > 0) println("$readable other file(s) are formatted correctly")
        }
    } else {
        if (formattedCount > 0) {
            println("Formatted $formattedCount file(s)")
        } else {
            if (errorCount == 0) println("All ${filesToFormat.size} file(s) are already formatted") else if (readable > 0) println("$readable other file(s) are already formatted")
        }
    }

    if (errorCount > 0) {
        println("$errorCount file(s) had errors")
        kotlin.system.exitProcess(1)
    }
}


/**
 * Recursively collect all .mz files in a directory
 */
private fun collectMezzeFiles(dir: File, files: MutableList<File>) {
    dir.listFiles()?.forEach { file ->
        if (file.isDirectory) {
            // Skip hidden directories (like .deps, .mez) and build output
            if (!file.name.startsWith(".") && file.name != "build") {
                collectMezzeFiles(file, files)
            }
        } else if (file.extension == "mz") {
            files.add(file)
        }
    }
}

/**
 * Enhanced error reporting functions
 */
private fun printTypeError(error: TypeCheckError) {
    println("Error: Type Error")
    println("-".repeat(50))
    
    // Print location if available
    if (error.loc != null) {
        val loc = error.loc!!
        println("Location: line ${loc.startLine}, column ${loc.startCol}")
        println()
    }
    
    // Print error message with better formatting
    when (error.errorType) {
        ErrorType.TYPE_MISMATCH -> {
            println("Type Mismatch")
            val expected = error.metadata["expected"] as? MezzeType
            val actual = error.metadata["actual"] as? MezzeType
            if (expected != null && actual != null) {
                println("   Expected: ${prettyPrintType(expected)}")
                println("   Actual:   ${prettyPrintType(actual)}")
            } else {
                println("   ${error.message}")
            }
        }
        ErrorType.UNDEFINED_VARIABLE -> {
            println("Undefined Variable")
            val variable = error.metadata["variable"] as? String
            if (variable != null) {
                println("   Variable '$variable' is not defined in the current scope")
                println()
                println("Hint: Tip: Check for typos or make sure the variable is declared before use")
            } else {
                println("   ${error.message}")
            }
        }
        ErrorType.MISSING_FIELD -> {
            println("Missing Field")
            val field = error.metadata["field"] as? String
            val type = error.metadata["type"] as? MezzeType
            if (field != null && type != null) {
                println("   Field '$field' not found in type ${prettyPrintType(type)}")
                println()
                println("Hint: Tip: Check the field name for typos")
            } else {
                println("   ${error.message}")
            }
        }
        ErrorType.INEXHAUSTIVE_MATCH -> {
            println("Non-exhaustive Pattern Match")
            @Suppress("UNCHECKED_CAST")
            val missing = error.metadata["missing"] as? List<String>
            if (missing != null) {
                println("   Missing patterns: ${missing.joinToString(", ")}")
                println()
                println("Hint: Tip: Add cases for all missing patterns to make the match exhaustive")
            } else {
                println("   ${error.message}")
            }
        }
        else -> {
            println("${error.errorType.name.replace("_", " ").lowercase().replaceFirstChar { it.uppercase() }}")
            println("   ${error.message}")
        }
    }
    
    println()
    println("Hint: For more help, see: https://mezze-lang.org/docs/type-errors")
}

/**
 * A typed, user-facing CLI error: polished message + optional hint to stderr;
 * the underlying cause's stack trace only under `--verbose`. This is the
 * graceful path commands opt into by throwing [MezzeCliError].
 */
private fun printCliError(error: com.mezze.language.cli.MezzeCliError) {
    val verbose = com.mezze.language.cli.CliContext.verbose
    val msg = com.mezze.language.cli.commands.CliMessages()
    // Only offer the "--verbose for trace" hint when there's actually a cause
    // to show and we're not already verbose.
    val showTraceHint = !verbose && error.cause != null
    System.err.println(msg.generalError(error.message, error.hint, showTraceHint))
    if (verbose) error.cause?.printStackTrace()
}

/**
 * Backstop for genuinely unexpected exceptions that weren't wrapped in a
 * [MezzeCliError]. Renders a graceful one-liner to stderr by default; the raw
 * JVM/Truffle stack trace appears ONLY under `--verbose`, so a normal command
 * never dumps a trace at the user. (Was: an unconditional printStackTrace to
 * stdout with an "Error: Error" header.)
 */
private fun printGeneralError(error: Exception) {
    val verbose = com.mezze.language.cli.CliContext.verbose
    val msg = com.mezze.language.cli.commands.CliMessages()
    val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    System.err.println(msg.generalError(detail, hint = null, showTraceHint = !verbose))
    if (verbose) error.printStackTrace()
}

/**
 * Compute Levenshtein distance between two strings.
 * Used for "did you mean?" suggestions.
 */
private fun levenshteinDistance(s1: String, s2: String): Int {
    val m = s1.length
    val n = s2.length
    val dp = Array(m + 1) { IntArray(n + 1) }

    for (i in 0..m) dp[i][0] = i
    for (j in 0..n) dp[0][j] = j

    for (i in 1..m) {
        for (j in 1..n) {
            val cost = if (s1[i - 1] == s2[j - 1]) 0 else 1
            dp[i][j] = minOf(
                dp[i - 1][j] + 1,      // deletion
                dp[i][j - 1] + 1,      // insertion
                dp[i - 1][j - 1] + cost // substitution
            )
        }
    }
    return dp[m][n]
}

