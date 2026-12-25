package com.mezze.language.cli.config

/**
 * The configuration flags, accepted by every command and in any position
 * before a `--` (after it, arguments belong to the user's program):
 *
 *     --native=<build>         `quick` or `full` (the last one wins); implies --native
 *     --jvm-opt <opt>          one JVM option, repeatable
 *     --native-opt <opt>       one native-image option, repeatable
 *     --engine-opt <k>=<v>     one Truffle engine option, repeatable
 *     --tool-opt <opt>         one runtime option for mez itself (`-Xms1g`), repeatable
 *     --store-dir <dir>  --out-dir <dir>  --deps-dir <dir>  --mezze-home <dir>
 *     --app <name>             one app; else the first `[[app]]`
 *     --app-all                every app in turn (check, build); never with --app
 *
 * Every value flag takes `--flag=value` or `--flag value`. [parse] strips these
 * from the argument list ([rest]) — except `--app` and `--app-all`, which commands
 * still read themselves — and records anything malformed as a [ConfigProblem] rather than
 * failing, so the up-front validation reports it with everything else.
 */
data class ConfigFlags(
    /** `--native=<build>` exactly as given; checked by the resolver. */
    val nativeBuild: Sourced<String>? = null,
    val jvmOpts: List<Sourced<String>> = emptyList(),
    val nativeOpts: List<Sourced<String>> = emptyList(),
    /** `key=value` exactly as given; split and checked by the resolver. */
    val engineOpts: List<Sourced<String>> = emptyList(),
    /** `--tool-opt` values: runtime options for the `mez` process itself. */
    val toolOpts: List<Sourced<String>> = emptyList(),
    val storeDir: Sourced<String>? = null,
    val outDir: Sourced<String>? = null,
    val depsDir: Sourced<String>? = null,
    val mezzeHome: Sourced<String>? = null,
    val app: Sourced<String>? = null,
    /** `--app-all`: every `[[app]]` in turn, for the commands that take it ([APP_ALL_COMMANDS]). */
    val appAll: Boolean = false,
    /** `--app` was given, with a value or without: [app] is null for the latter. */
    val appGiven: Boolean = false,
    val problems: List<ConfigProblem> = emptyList(),
    /** The arguments with every config flag but `--app` removed. */
    val rest: List<String> = emptyList(),
) {
    companion object {
        val EMPTY = ConfigFlags()

        private const val NATIVE_BUILD = "--native"
        private const val JVM = "--jvm-opt"
        private const val NATIVE = "--native-opt"
        private const val ENGINE = "--engine-opt"
        const val TOOL = "--tool-opt"
        private const val STORE = "--store-dir"
        private const val OUT = "--out-dir"
        private const val DEPS = "--deps-dir"
        private const val HOME = "--mezze-home"
        private const val APP = "--app"
        const val APP_ALL = "--app-all"

        /** The commands `--app-all` means something to: the ones that do an app's work and finish. */
        val APP_ALL_COMMANDS = setOf("check", "build")

        private val VALUE_FLAGS = listOf(JVM, NATIVE, ENGINE, TOOL, STORE, OUT, DEPS, HOME, APP)

        /** Flags that once existed and were renamed; using one is an error that names the new spelling. */
        private val RENAMED = mapOf("--out" to OUT)

        /**
         * [flags] with the problems only [command] can tell: `--app-all` given to a command that runs one app,
         * or beside `--app`. Each fix is the command line to type instead.
         */
        fun forCommand(flags: ConfigFlags, command: String): ConfigFlags {
            if (!flags.appAll) return flags
            val problem = if (command !in APP_ALL_COMMANDS) ConfigProblem(
                key = APP_ALL, source = Source.Flag(APP_ALL), value = null,
                message = "`mez $command` runs one app at a time; `$APP_ALL` is for " +
                    APP_ALL_COMMANDS.joinToString(" and ") { "`mez $it`" },
                fix = "run `mez $command --app <name>`, or `mez $command` for the first app",
            ) else if (flags.appGiven) {
                val verb = if (command == "build") "builds" else "checks"
                val one = flags.app?.value?.let { "$APP $it" } ?: "$APP <name>"
                ConfigProblem(
                    key = APP, source = Source.Flag(APP), value = flags.app?.value?.let { "\"$it\"" },
                    message = "can't be used with `$APP_ALL`: `$APP` $verb one app, `$APP_ALL` $verb every app",
                    fix = "run `mez $command $one` for one app, or `mez $command $APP_ALL` for all of them",
                )
            } else return flags
            return flags.copy(problems = flags.problems + problem)
        }

        fun parse(args: List<String>): ConfigFlags {
            var build: Sourced<String>? = null
            val jvm = mutableListOf<Sourced<String>>()
            val native = mutableListOf<Sourced<String>>()
            val engine = mutableListOf<Sourced<String>>()
            val tool = mutableListOf<Sourced<String>>()
            var store: Sourced<String>? = null
            var out: Sourced<String>? = null
            var deps: Sourced<String>? = null
            var home: Sourced<String>? = null
            var app: Sourced<String>? = null
            var sawApp = false
            var appAll = false
            // With `--app-all` there, a bare `--app` is the conflict [forCommand] reports, not a missing value.
            val hasAppAll = APP_ALL in args.takeWhile { it != "--" }
            val problems = mutableListOf<ConfigProblem>()
            val rest = mutableListOf<String>()

            var i = 0
            while (i < args.size) {
                val a = args[i]
                if (a == "--") { rest.addAll(args.subList(i, args.size)); break }
                if (a.startsWith("$NATIVE_BUILD=")) {
                    // `--native=full` both asks for a native build and says which;
                    // the command still sees a plain `--native`.
                    build = Sourced(a.substringAfter('='), Source.Flag(NATIVE_BUILD))
                    rest += NATIVE_BUILD
                    i++; continue
                }
                if (a == APP_ALL) { appAll = true; rest += a; i++; continue }
                if (a.startsWith("$APP_ALL=")) {
                    problems += ConfigProblem(
                        key = APP_ALL, source = Source.Flag(APP_ALL), value = null,
                        message = "`$APP_ALL` takes no value",
                        fix = "write `$APP_ALL` for every app, or `$APP <name>` for one",
                    )
                    i++; continue
                }
                if (a == "-O1" || a == "-O2") {
                    // The numbered levels are gone; say what replaced them rather
                    // than leave the flag to be ignored.
                    problems += ConfigProblem(
                        key = a, source = Source.Flag(a), value = null,
                        message = "`$a` was removed: native builds are named now",
                        fix = if (a == "-O2") "use `--native=full`" else "use `--native` (quick is the default)",
                    )
                    i++; continue
                }
                val renamedTo = RENAMED.entries.firstOrNull { (old, _) -> a == old || a.startsWith("$old=") }?.value
                if (renamedTo != null) {
                    val old = a.substringBefore('=')
                    problems += ConfigProblem(
                        key = old, source = Source.Flag(old), value = null,
                        message = "`$old` was renamed",
                        fix = "use `$renamedTo <dir>` (or [paths] out = \"<dir>\" in Mezze.toml)",
                    )
                    // Consume its value too, so it is not mistaken for a positional.
                    i += if (a.contains('=') || i + 1 >= args.size) 1 else 2
                    continue
                }
                val flag = VALUE_FLAGS.firstOrNull { a == it || a.startsWith("$it=") }
                if (flag == null) { rest += a; i++; continue }

                val value: String? = if (a.startsWith("$flag=")) {
                    a.substring(flag.length + 1)
                } else {
                    // `--jvm-opt -Xmx2g`: the value of an option flag starts with
                    // `-` by nature, so take the next argument whatever it is. For
                    // the others, a following flag means the value was left out.
                    val next = args.getOrNull(i + 1)
                    val takesDash = flag == JVM || flag == NATIVE || flag == TOOL
                    if (next != null && next != "--" && (takesDash || !next.startsWith("-"))) { i++; next } else null
                }
                i++
                if (flag == APP) { sawApp = true; rest += if (value != null) "$APP=$value" else APP }
                if (value == null) {
                    if (flag == APP && hasAppAll) continue
                    problems += ConfigProblem(
                        key = flag, source = Source.Flag(flag), value = null,
                        message = "`$flag` needs a value",
                        fix = "write `$flag=<value>` or `$flag <value>`",
                    )
                    continue
                }
                val s = Sourced(value, Source.Flag(flag))
                when (flag) {
                    JVM -> jvm += s
                    NATIVE -> native += s
                    ENGINE -> engine += s
                    TOOL -> tool += s
                    STORE -> store = s
                    OUT -> out = s
                    DEPS -> deps = s
                    HOME -> home = s
                    APP -> app = s
                }
            }
            return ConfigFlags(build, jvm, native, engine, tool, store, out, deps, home, app, appAll, sawApp, problems, rest)
        }
    }
}
