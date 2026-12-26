package com.mezze.language.cli.spec

/** The options and grammar pieces several commands share, and those of `mez` itself. */
object Options {

    // ── every command ──────────────────────────────────────────────────────────────────────────────

    val HELP = Option("--help", "Show this help", short = "-h")
    val VERBOSE = Option("--verbose", "Show full error traces and diagnostic output", short = "-V")

    /** What `mez` takes before any command. */
    val TOP = listOf(
        HELP,
        Option("--version", "Show the version", short = "-v"),
        VERBOSE,
        Option("--explain", "The long-form docs for an error code (e.g. T0201)", Value("CODE", ValueKind.ERROR_CODE)),
    )

    // ── which app: the commands that run, build or check one take it in their grammar ─────────────

    val APP = Option("--app", "Pick an [[app]] by name (default: the first in Mezze.toml)", Value("name", ValueKind.APP))
    val APP_ALL = Option("--app-all", "Every [[app]] in turn; fails if any does")

    /** One app (the first unless named), or every app in turn. */
    val APP_OR_ALL = oneOf(choice("one app", APP), choice("every app", APP_ALL))

    // ── the configuration flags: every command that takes configuration (ConfigFlags reads them) ──

    val NATIVE = Option("--native", "Also build a native binary: quick (seconds) or full (its own runtime)",
        Value("build", ValueKind.CHOICE, listOf("quick", "full")), Takes.OPTIONAL_VALUE, short = "-n")
    val JVM_OPT = Option("--jvm-opt", "A JVM option (repeatable)", Value("opt"), Takes.DASHED_VALUE, repeatable = true)
    val NATIVE_OPT = Option("--native-opt", "A native-image option for a full build (repeatable)", Value("opt"), Takes.DASHED_VALUE, repeatable = true)
    val ENGINE_OPT = Option("--engine-opt", "A Truffle engine option (repeatable)", Value("key=value"), repeatable = true)
    val TOOL_OPT = Option("--tool-opt", "A runtime option for mez itself, e.g. -Xms1g (repeatable)", Value("opt"), Takes.DASHED_VALUE, repeatable = true)
    val STORE_DIR = Option("--store-dir", "The project store (default .mez)", Value("dir", ValueKind.DIR))
    val OUT_DIR = Option("--out-dir", "Build output (default .build)", Value("dir", ValueKind.DIR))
    val DEPS_DIR = Option("--deps-dir", "The dependency cache", Value("dir", ValueKind.DIR))
    val MEZZE_HOME = Option("--mezze-home", "mez's home (default ~/.mezze)", Value("dir", ValueKind.DIR))

    val CONFIG = listOf(NATIVE, JVM_OPT, NATIVE_OPT, ENGINE_OPT, TOOL_OPT, STORE_DIR, OUT_DIR, DEPS_DIR, MEZZE_HOME)

    /** Spellings of the configuration flags that are gone: refused with what replaced them, never ignored. */
    val RETIRED = listOf(
        Option("-O1", "", hidden = true, retired = Retired("was removed: native builds are named now", "--native", " (quick is the default)")),
        Option("-O2", "", hidden = true, retired = Retired("was removed: native builds are named now", "--native=full")),
        Option("--out", "", Value("dir", ValueKind.DIR), hidden = true,
            retired = Retired("was renamed", "--out-dir <dir>", " (or [paths] out = \"<dir>\" in Mezze.toml)")),
    )

    // ── shared by a few commands ───────────────────────────────────────────────────────────────────

    val JSON = Option("--json", "Machine-readable JSON instead of text")
    val DEPTH = Option("--depth", "Stop printing a value below this depth", Value("N", ValueKind.NUMBER), Takes.JOINED_VALUE)
    val ITEMS = Option("--items", "Print at most this many items of a collection", Value("N", ValueKind.NUMBER), Takes.JOINED_VALUE)
    val TIMEOUT = Option("--timeout", "Give up after this many seconds", Value("SECONDS", ValueKind.NUMBER), Takes.JOINED_VALUE)
    val REQUIRE_JIT = Option("--require-jit", "Fail rather than run without the Graal JIT")
    val SESSION = Option("--session", "The session file of a running runtime", Value("file", ValueKind.PATH), Takes.JOINED_VALUE, hidden = true)

    /** What `mez dev` and `mez exec` take to debug or profile the run (DevCommand reads them). */
    val RUN = all(
        Option("--inspect", "Attach Chrome DevTools or VS Code's debugger"),
        Option("--inspect-brk", "As --inspect, stopping before main"),
        Option("--dap", "Serve the Debug Adapter Protocol (=<port> picks the port)", Value("port", ValueKind.NUMBER), Takes.OPTIONAL_VALUE),
        Option("--dap-brk", "As --dap, stopping before main"),
        Option("--profile", "CPU sampler → .mez/profile/mezze-profile.txt"),
        Option("--coverage", "Line coverage → .mez/profile/mezze-coverage.txt"),
        Option("--allocations", "Allocation tracer → .mez/profile/mezze-allocations.txt"),
        Option("--trace-jit", "Trace Graal compilations and deopts to stderr"),
        Option("--insight", "Attach a GraalVM Insight probe", Value("file", ValueKind.PATH), Takes.JOINED_VALUE),
        REQUIRE_JIT,
    )

    /** The note a project command's help ends with: the configuration flags it also takes. */
    val CONFIG_NOTE = Section("CONFIGURATION", listOf(
        "The configuration flags (--store-dir, --jvm-opt, --engine-opt, … see `mez --help`) work here too;",
        "`mez config` shows every effective setting and where it came from.",
    ))
}
