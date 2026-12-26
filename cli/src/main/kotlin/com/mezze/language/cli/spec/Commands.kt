package com.mezze.language.cli.spec

import com.mezze.language.cli.spec.Options.APP
import com.mezze.language.cli.spec.Options.APP_ALL
import com.mezze.language.cli.spec.Options.CONFIG_NOTE
import com.mezze.language.cli.spec.Options.DEPTH
import com.mezze.language.cli.spec.Options.ENGINE_OPT
import com.mezze.language.cli.spec.Options.ITEMS
import com.mezze.language.cli.spec.Options.JSON
import com.mezze.language.cli.spec.Options.JVM_OPT
import com.mezze.language.cli.spec.Options.NATIVE
import com.mezze.language.cli.spec.Options.NATIVE_OPT
import com.mezze.language.cli.spec.Options.OUT_DIR
import com.mezze.language.cli.spec.Options.REQUIRE_JIT
import com.mezze.language.cli.spec.Options.RUN
import com.mezze.language.cli.spec.Options.SESSION
import com.mezze.language.cli.spec.Options.TIMEOUT

/**
 * Every `mez` command. A command still reads its own arguments: what it reads must be declared here, or
 * [OptionCheck] refuses the command line before the command sees it.
 */
object Commands {

    fun find(word: String): Command? = ALL.firstOrNull { word in it.names }

    // ── PROJECT ────────────────────────────────────────────────────────────────────────────────────

    private val init = Command("init", "Create a new Mezze package",
        usage = "mez init <name>|. [--lib] [--app]",
        description = listOf(
            "`<name>` makes a new folder; `.` initialises the current directory in place (for an existing",
            "repo: appends to its .gitignore, refuses if Mezze.toml exists).",
        ),
        arguments = listOf(Argument("name", "The package to create, or `.` for this directory", required = true)),
        options = listOf(
            Option("--lib", "Create a library package"),
            Option("--app", "Create an app package (the default; with --lib, both)"),
        ),
        examples = listOf(
            Example("mez init my_app", "An app in a new folder"),
            Example("mez init .", "Initialise the current directory"),
            Example("mez init my_lib --lib", "A library"),
            Example("mez init my_pkg --lib --app", "Both"),
        ),
        takesConfig = false,
    )

    private val dev = Command("dev", "Run the app; watch the files and run again on save",
        description = listOf("Press 'r' to re-run, 'q' to quit, 'h' for help."),
        options = listOf(Option("--no-watch", "Run once and exit", aliases = listOf("--nw")), APP) + RUN,
        examples = listOf(
            Example("mez dev", "Watch and hot-reload"),
            Example("mez dev --no-watch", "Run once and exit"),
            Example("mez dev --profile --no-watch", "Profile one run"),
            Example("mez dev --insight=trace.js", "Run with a JS probe"),
            Example("mez dev --app server", "Run a specific app"),
        ),
        notes = listOf(CONFIG_NOTE),
        passesProgramArgs = true,
    )

    private val exec = Command("exec", "Run the app once, or a single .mz file",
        usage = "mez exec [--app <name> | <file.mz>] [-- <program args>]",
        description = listOf(
            "The same path as `mez dev` (load → typecheck → lower → run), without the file watcher and",
            "without writing anything to disk.",
        ),
        arguments = listOf(Argument("file.mz", "Run one file on its own (entry `main`); no Mezze.toml needed", ValueKind.MZ_FILE)),
        options = listOf(APP) + RUN,
        examples = listOf(
            Example("mez exec", "Run the first app"),
            Example("mez exec --app server", "Run the app named server"),
            Example("mez exec scripts/seed.mz", "Run a script"),
            Example("mez exec --app cli -- --verbose", "Arguments for the program"),
        ),
        notes = listOf(CONFIG_NOTE),
        passesProgramArgs = true,
    )

    private val build = Command("build", "Build the app to a standalone JAR, and a native binary",
        options = listOf(APP, APP_ALL, OUT_DIR, NATIVE, JVM_OPT, NATIVE_OPT, ENGINE_OPT, REQUIRE_JIT,
            Option("--require-native", "Fail rather than build without native-image", hidden = true)),
        examples = listOf(
            Example("mez build", "The first app → .build/"),
            Example("mez build --app server", "A specific app"),
            Example("mez build --app-all", "Every app"),
            Example("mez build --out-dir dist", "Write to dist/ instead"),
            Example("mez build --native", "Also a native binary (quick)"),
            Example("mez build --native=full", "A native binary with its own runtime"),
        ),
        notes = listOf(
            Section("NATIVE BUILDS", listOf(
                "quick: your app on the standard prebuilt runtime; rebuilds in seconds.",
                "full:  native-image builds a runtime just for this app (~77 s); takes --native-opt,",
                "       can be stripped and code-signed normally. Both run at the same speed.",
                "With -V, native-image's output streams live (MEZZE_NATIVE_VERBOSE=1 does the same).",
            )),
            Section("OUTPUT (--out-dir > MEZZE_OUT_DIR > [paths] out > .build/)", listOf(
                "One app:      <out>/<package-name>.jar + launcher",
                "Several apps: <out>/<app-name>/<app-name>.jar + launcher",
            )),
            CONFIG_NOTE,
        ),
    )

    private val check = Command("check", "Type check the project, or one file and what it imports",
        usage = "mez check [options] [<file.mz>]",
        description = listOf("Prints what is wrong, or that nothing is."),
        arguments = listOf(Argument("file.mz", "Check this file and its imports instead of an app", ValueKind.MZ_FILE)),
        options = listOf(Option("--types", "Also print every declaration's type"), APP, APP_ALL, JSON),
        examples = listOf(
            Example("mez check", "The first app in Mezze.toml"),
            Example("mez check --app server", "A specific app"),
            Example("mez check --app-all", "Every app (CI)"),
            Example("mez check src/app.mz", "A file and its imports"),
            Example("mez check --types", "Also print the types"),
            Example("mez check --json", "JSON for CI and tools"),
        ),
        notes = listOf(
            Section("JSON LOCATIONS", listOf(
                "Lines and columns count from 1; a column counts UTF-16 code units (a tab is 1).",
                "A diagnostic's `location` ends at endLine:endCol INCLUSIVE: its last character.",
                "A fix's `edits` replace start..end with `newText`, end EXCLUSIVE (start == end inserts).",
                "The output's `positions` field says the same.",
            )),
            CONFIG_NOTE,
        ),
    )

    private val config = Command("config", "Show every setting and where it came from",
        description = listOf(
            "Each effective setting with its source: default, Mezze.toml:<line>, env <NAME> or flag <--flag>.",
            "Precedence, highest first: flag > env > Mezze.toml > default.",
        ),
        options = listOf(APP),
        subcommands = listOf(
            Command("explain", "What a setting does, its default and an example",
                arguments = listOf(Argument("key", "The setting", ValueKind.CONFIG_KEY, required = true))),
        ),
        examples = listOf(
            Example("mez config", "Every setting"),
            Example("mez config --app server", "One app's settings"),
            Example("mez config explain jvm", "What a key does"),
        ),
    )

    private val eval = Command("eval", "Evaluate one expression in the app module's scope",
        usage = "mez eval '<expression>' [options]",
        description = listOf(
            "Prints the expression's VALUE (where `mez exec` gives a program's console output). Every import",
            "and top-level declaration of the app module is in scope. Evaluates the code as SAVED on disk;",
            "definitions do not accumulate between runs (see `mez repl`).",
        ),
        arguments = listOf(Argument("expression", "The code to evaluate", required = true)),
        options = listOf(
            Option("--type", "Show the type too"), JSON, DEPTH, ITEMS, TIMEOUT, SESSION,
            Option("--session-id", "The session to evaluate in", Value("id"), Takes.JOINED_VALUE, hidden = true),
        ),
        examples = listOf(
            Example("mez eval '1 + 2'"),
            Example("mez eval 'greet { name = \"world\" }'", "Call your own function"),
            Example("mez eval '[1, 2, 3]' --type", "Show the type too"),
            Example("mez eval 'big_value' --depth=2", "Stop descending at depth 2"),
            Example("mez eval 'config' --json", "The value as a structured tree"),
        ),
        freeText = true,
    )

    private val repl = Command("repl", "An interactive session where definitions accumulate",
        description = listOf(
            "In the app module's scope. A `let`/`type`/`effect`/`ability`/`impl` you enter stays in scope for",
            "later lines, and redefining a name shadows the earlier one. It attaches to a running `mez dev`",
            "when there is one, and otherwise starts a runtime of its own.",
        ),
        options = listOf(DEPTH, ITEMS, TIMEOUT),
        notes = listOf(Section("INSIDE THE REPL", listOf(
            ":type <expr>   the expression's type, without evaluating it",
            ":scope         the imports and definitions in scope",
            ":reset         forget every definition",
            ":quit          leave (same as Ctrl-D)",
        ))),
    )

    private val sample = Command("sample", "Run a function on generated arguments and show both",
        usage = "mez sample <function> [options]",
        description = listOf(
            "The arguments come from the Arbitrary instances the compiler derives: there is nothing to",
            "configure. The SEED is printed every time; pass it back with --seed to reproduce a run.",
            "Output is a table: one row per draw, one column per argument, the result last.",
            "A function with an unhandled effect is refused rather than run.",
        ),
        arguments = listOf(Argument("function", "The function to sample", required = true)),
        options = listOf(
            Option("--count", "How many rows to draw", Value("N", ValueKind.NUMBER), Takes.JOINED_VALUE),
            Option("--seed", "Reproduce an earlier run exactly", Value("N", ValueKind.NUMBER), Takes.JOINED_VALUE),
            Option("--file", "The module declaring the function (default: the app module)", Value("path", ValueKind.MZ_FILE), Takes.JOINED_VALUE),
            Option("--size", "How large generated values grow", Value("N", ValueKind.NUMBER), Takes.JOINED_VALUE),
            Option("--enumerate", "Enumerate small types up to this many values", Value("N", ValueKind.NUMBER), Takes.JOINED_VALUE),
            JSON, DEPTH, ITEMS, TIMEOUT, SESSION,
        ),
        examples = listOf(
            Example("mez sample total", "One row"),
            Example("mez sample total --count=10", "Ten rows, one seeded batch"),
            Example("mez sample total --seed=258868", "Reproduce an earlier run"),
            Example("mez sample total --json", "The rows as data"),
        ),
    )

    // ── TOOLS ──────────────────────────────────────────────────────────────────────────────────────

    private val fmt = Command("fmt", "Format Mezze source code", Group.TOOLS,
        usage = "mez fmt [--check] [<path>...]",
        description = listOf("Without paths, formats every .mz file under the current directory."),
        arguments = listOf(Argument("path", "Files or directories to format", ValueKind.PATH, many = true)),
        options = listOf(Option("--check", "Change nothing; exit 1 if a file needs formatting")),
        examples = listOf(
            Example("mez fmt", "Every .mz file here and below"),
            Example("mez fmt src/", "Every .mz file in src/"),
            Example("mez fmt app.mz lib.mz", "These files"),
            Example("mez fmt --check", "For CI: are they formatted?"),
        ),
        takesConfig = false,
    )

    private val lsp = Command("lsp", "Start the language server (for editors)", Group.TOOLS,
        description = listOf(
            "Speaks the Language Server Protocol on stdin/stdout. It keeps a log of every run in",
            "~/.mezze/logs/lsp (the newest 10); MEZZE_LSP_LOG_DIR moves it, MEZZE_LSP_LOG=off turns it off.",
        ),
        options = listOf(
            Option("--stdio", "Talk over stdin/stdout (the default)"),
            Option("--logs", "Print where the log is, and the newest one"),
            Option("--version", "Print the version", short = "-v"),
        ),
        takesConfig = false,
        checksOptions = false,
    )

    private val index = Command("index", "Index the project for search, doc and other tools", Group.TOOLS,
        description = listOf("Writes every declaration, its type and its references to .mez/store/src.sqlite."),
    )

    private val search = Command("search", "Find declarations by type, name, callers, effects…", Group.TOOLS,
        usage = "mez search '<type or name>' [options]",
        description = listOf(
            "A query with type syntax ({ } [ ] < > | ' ->) searches by TYPE; anything else by name or doc",
            "comment. In a type, a type variable means \"I do not care what this is\" and `...` in a record",
            "\"and any other fields\". Exact matches rank first, then signatures more general than the query.",
            "Reads the index: run `mez check` or `mez index` first.",
        ),
        arguments = listOf(Argument("query", "A type or a name", many = true)),
        options = listOf(
            Option("--type", "Search by type, whatever the query looks like"),
            Option("--name", "Search by name, whatever the query looks like"),
            Option("--impls", "The impls of an ability"),
            Option("--implements", "The abilities a type implements"),
            Option("--callers", "What calls a declaration"),
            Option("--callees", "What a declaration calls"),
            Option("--effects", "The effects a declaration performs"),
            Option("--performers", "The performers of an effect"),
            Option("--refs", "Every reference to a declaration"),
            Option("--unused", "Declarations nothing uses"),
            Option("--limit", "Show at most this many matches (default 25)", Value("N", ValueKind.NUMBER), Takes.JOINED_VALUE),
            JSON,
        ),
        examples = listOf(
            Example("mez search '{ x: Int, y: Int } -> Int'", "An exact shape"),
            Example("mez search '{ x: 'a } -> 'a'", "Anything shaped like identity"),
            Example("mez search '{ xs: ['a], ... } -> Int'", "A sequence in, an Int out, any other arguments"),
            Example("mez search '{ msg: Str } -> {} <Log>'", "Something that logs"),
            Example("mez search --impls Ord", "Which types implement Ord"),
            Example("mez search --implements 'Deque Int'", "Which abilities Deque Int has"),
            Example("mez search sort", "Name or doc contains `sort`"),
            Example("mez search --name Int", "Force a name search"),
            Example("mez search fold --callers", "What calls fold"),
        ),
        freeText = true,
    )

    private val doc = Command("doc", "Everything the index knows about one declaration", Group.TOOLS,
        description = listOf(
            "Signature, doc comment, metadata, effects (declared and reached), ability impls, callers,",
            "callees and references. Reads the index: run `mez check` or `mez index` first.",
        ),
        arguments = listOf(Argument("name", "A declaration; qualify an ambiguous one", required = true)),
        options = listOf(JSON),
        examples = listOf(
            Example("mez doc fold"),
            Example("mez doc 'std::collections::seq::size'", "Qualify an ambiguous name"),
            Example("mez doc Ord", "An ability, with its impls"),
            Example("mez doc Log --json", "Machine-readable"),
        ),
    )

    // ── ENVIRONMENT ────────────────────────────────────────────────────────────────────────────────

    private val doctor = Command("doctor", "Report the JDK/GraalVM mez found, and how to set up JIT/native", Group.ENVIRONMENT,
        description = listOf("Installs nothing. See also `mez setup graalvm`."),
    )

    private val setup = Command("setup", "Install or register a GraalVM", Group.ENVIRONMENT,
        subcommands = listOf(
            Command("graalvm", "Install or register a GraalVM for JIT and native builds",
                description = listOf(
                    "By default downloads GraalVM CE for this OS and CPU into ~/.mezze/graalvm/<line>.",
                    "mez never installs a GraalVM on its own; `mez doctor` shows what is detected.",
                ),
                options = listOf(
                    Option("--path", "Register a GraalVM you already have", Value("dir", ValueKind.DIR)),
                    Option("--url", "Download from this tarball URL (a mirror, air-gapped)", Value("url")),
                    Option("--line", "The GraalVM line to fetch (default: what this mez bundles)", Value("x.y")),
                ),
            ),
        ),
    )

    private val channel = Argument("channel", "A track (\"0.1\", \"nightly\") or a version", ValueKind.TOOLCHAIN, required = true)

    private val toolchain = Command("toolchain", "Manage installed mez toolchain versions", Group.ENVIRONMENT,
        description = listOf(
            "A channel is a track (\"0.1\", \"nightly\") or an exact version (\"0.1.3\").",
            "Precedence: +<ver> > MEZ_VERSION > project [toolchain] > global default > latest installed.",
        ),
        subcommands = listOf(
            Command("list", "The installed toolchains (the default)"),
            Command("which", "Which toolchain is active here, and why", aliases = listOf("show")),
            Command("default", "Set the global default channel", arguments = listOf(channel)),
            Command("pin", "Pin this project to a channel ([toolchain] in Mezze.toml)", arguments = listOf(channel)),
            Command("install", "Install a release tarball",
                arguments = listOf(Argument("src", "A path, or url#sha256:<hash>", ValueKind.PATH, required = true))),
            Command("remove", "Uninstall a toolchain", aliases = listOf("uninstall"),
                arguments = listOf(Argument("version", "The version to remove", ValueKind.TOOLCHAIN, required = true))),
            Command("dir", "The active toolchain's directory"),
            Command("shell", "The runtime `mez build --native` (quick) copies; built if missing",
                options = listOf(Option("--rebuild", "Build it again"))),
        ),
    )

    // ── not yet wired to a dependency backend (#108): accepted, not shown ──────────────────────────

    private val sync = Command("sync", "Fetch the dependencies in Mezze.toml", hidden = true,
        options = listOf(
            Option("--clean", "Download every dependency again"),
            Option("--force", "Recompile the dependencies from source"),
            Option("--locked", "Verify against Mezze.lock instead of writing it"),
            Option("--verbose", "A line per package", short = "-v"),
        ),
    )

    private val add = Command("add", "Add a dependency", hidden = true,
        arguments = listOf(Argument("name", "The package", required = true)),
        options = listOf(
            Option("--dev", "A dev dependency"),
            Option("--path", "A package on disk", Value("dir", ValueKind.DIR)),
            Option("--url", "A package at a URL (url#sha256:<hash>)", Value("url")),
        ),
    )

    private val remove = Command("remove", "Remove a dependency", hidden = true,
        arguments = listOf(Argument("name", "The package", required = true)),
    )

    val ALL: List<Command> = listOf(
        init, dev, exec, build, check, config, eval, repl, sample,
        fmt, lsp, index, search, doc,
        doctor, setup, toolchain,
        sync, add, remove,
    )
}
