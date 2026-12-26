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

    // `COMPLETE=<shell> mez …`: tab completion, answered and done before anything else is set up (on every
    // TAB), by the toolchain the proxy just chose. A COMPLETE naming no shell mez knows is an ordinary run.
    System.getenv(com.mezze.language.cli.spec.completion.Completion.ENV)?.let { shell ->
        val answered = com.mezze.language.cli.spec.completion.Completion.respond(
            shell, rawArgs.toList(), System.getenv(), File(System.getProperty("user.dir")), System.out)
        if (answered) { System.out.flush(); kotlin.system.exitProcess(0) }
    }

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
        println(com.mezze.language.cli.spec.Help.top(displayVersion()))
        kotlin.system.exitProcess(1)
    }

    val command = args[0]
    val commandArgs = args.drop(1)

    // Handle global flags - only when they are the first argument (no command)
    if (command == "--help" || command == "-h") {
        println(com.mezze.language.cli.spec.Help.top(displayVersion()))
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

    // The command line read against what the command takes (spec.Commands): its help, or what in it the
    // command does not take, before the command sees it.
    val spec = com.mezze.language.cli.spec.Commands.find(command) ?: run {
        System.err.println(com.mezze.language.cli.config.ConfigReport.render(listOf(com.mezze.language.cli.spec.OptionCheck.unknownCommand(command))))
        kotlin.system.exitProcess(1)
    }
    val line = com.mezze.language.cli.spec.CommandLine.read(spec, commandArgs)
    if (line.options.any { it.option == com.mezze.language.cli.spec.Options.HELP }) {
        println(com.mezze.language.cli.spec.Help.command(line.path))
        return
    }
    com.mezze.language.cli.spec.OptionCheck.problems(line).takeIf { it.isNotEmpty() }?.let {
        System.err.println(com.mezze.language.cli.config.ConfigReport.render(it))
        kotlin.system.exitProcess(1)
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
            // spec.Commands answered for the command above: one it declares and this does not run is a fault here.
            else -> error("`mez $command` is declared in spec.Commands but not dispatched")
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
        null -> println(com.mezze.language.cli.spec.Help.of("setup"))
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

