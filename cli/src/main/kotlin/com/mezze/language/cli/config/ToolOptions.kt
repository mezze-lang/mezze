package com.mezze.language.cli.config

import java.io.File

/**
 * Runtime options for the `mez` tool itself — `check`, `fmt`, the compile half
 * of `dev`, the LSP — as opposed to the apps it builds and runs (those take
 * `jvm` / MEZZE_JAVA_OPTS / `--jvm-opt`).
 *
 * The native `mez` is built with its heap policy (native-image-flags.txt,
 * `[cli-only-flags]`): a young generation of up to [BUILT_IN_YOUNG], collected
 * when it is full, from the start. Measured against minimum heaps of 256 MB,
 * 512 MB and 1 GB (`-Xms`), that policy is the best of them: a minimum heap
 * changed nothing for the LSP's or a check's resident size and made a cold
 * check's and `mez dev`'s collections longer (2026-12-12). A user can change
 * it, lowest layer first, later wins:
 *
 *     Mezze.toml   [tool] options = ["-Xmn1g"]
 *     env          MEZZE_TOOL_OPTS="-Xmn1g -Xmx4g"
 *     flag         --tool-opt=-Xmn1g   (repeatable)
 *
 * A native executable's heap is fixed when the process starts, so options found
 * in Mezze.toml, the environment or a flag are applied by running mez again with
 * them as its own runtime arguments ([planReexec] decides, [applyOrContinue]
 * does it). A process that already runs with them — the re-run itself, or a
 * user who passed them directly (`mez -Xms1g check`) — runs in place.
 */
object ToolOptions {

    const val ENV = "MEZZE_TOOL_OPTS"

    /** Set in the re-run's environment to the options it was given: it must not re-run again. */
    const val APPLIED_ENV = "MEZZE_TOOL_OPTS_APPLIED"

    /**
     * The young generation the native `mez` is built to use (`-R:MaxNewSize`
     * in native-image-flags.txt; a test keeps the two equal), named so
     * `mez config` can say what applies when nothing is configured.
     */
    const val BUILT_IN_YOUNG = "512m"
    const val BUILT_IN_YOUNG_BYTES = 536870912L

    private val SIZE = Regex("[0-9]+[kKmMgGtT]?")
    private val XX = Regex("-XX:([+-][A-Za-z][A-Za-z0-9]*|[A-Za-z][A-Za-z0-9]*=[^\\s=]+)")
    private val SIZED = listOf("-Xms", "-Xmx", "-Xmn", "-Xss")

    /**
     * Problems with one option (null when it is a runtime option mez can take):
     * `-Xms<size>`, `-Xmx<size>`, `-Xmn<size>`, `-Xss<size>`, `-XX:+Name`,
     * `-XX:-Name`, `-XX:Name=value` or `-Dkey=value`.
     */
    fun problemWith(option: String): Pair<String, String>? {
        SIZED.firstOrNull { option.startsWith(it) }?.let { prefix ->
            val size = option.substring(prefix.length)
            return if (SIZE.matches(size)) null
            else "is not a size: `$prefix` takes a number with an optional unit (k, m, g)" to "$prefix${suggestSize(size)}"
        }
        if (option.startsWith("-XX:")) {
            return if (XX.matches(option)) null
            else "is not a runtime option (`-XX:+Name`, `-XX:-Name` or `-XX:Name=value`)" to "e.g. -XX:+PrintGC"
        }
        if (option.startsWith("-D")) {
            val kv = option.substring(2)
            return if (kv.indexOf('=') > 0) null else "is not `-Dkey=value`" to "e.g. -Dmezze.flag=1"
        }
        return "is not a runtime option for mez (heap sizes, `-XX:` and `-D` options only)" to
            "e.g. -Xms1g; JVM options for an app go in its `jvm`"
    }

    private fun suggestSize(bad: String): String {
        val digits = bad.filter { it.isDigit() }
        val unit = bad.lastOrNull { it.lowercaseChar() in "kmgt" }?.lowercaseChar()
        return if (digits.isEmpty()) "1g" else digits + (unit ?: 'm')
    }

    /**
     * The tool options from every layer, lowest first, each validated: every
     * problem is added to [problems] (the option is left out).
     */
    fun resolve(
        toml: ManifestScan.Raw?,
        env: Sourced<String>?,
        flags: List<Sourced<String>>,
        problems: MutableList<ConfigProblem>,
    ): List<Sourced<String>> {
        val out = mutableListOf<Sourced<String>>()
        fun take(s: Sourced<String>, key: String) {
            val v = s.value
            when {
                v.isBlank() -> problems += ConfigProblem(key, s.source, ConfigResolver.quote(v), "is empty",
                    "give it a value, or remove it")
                v != v.trim() -> problems += ConfigProblem(key, s.source, ConfigResolver.quote(v),
                    "has leading or trailing whitespace (it is not trimmed for you)", "use ${ConfigResolver.quote(v.trim())}")
                v.split(Regex("\\s+")).size > 1 -> problems += ConfigProblem(key, s.source, ConfigResolver.quote(v),
                    "holds ${v.split(Regex("\\s+")).size} options in one string",
                    "write one option per string: ${v.split(Regex("\\s+")).joinToString(", ", "[", "]") { ConfigResolver.quote(it) }}")
                else -> {
                    val p = problemWith(v)
                    if (p == null) out += s
                    else problems += ConfigProblem(key, s.source, ConfigResolver.quote(v), p.first, p.second)
                }
            }
        }
        when (toml) {
            null -> {}
            is ManifestScan.Raw.StrList -> for (o in toml.values) take(Sourced(o, Source.Toml(toml.line)), "tool.options")
            else -> problems += ConfigProblem("tool.options", Source.Toml(toml.line), describe(toml),
                "must be an array of strings, one option each", "options = [\"-Xms1g\"]")
        }
        env?.let { e -> ConfigResolver.splitOpts(e).forEach { take(Sourced(it, e.source), ENV) } }
        flags.forEach { take(it, ConfigFlags.TOOL) }
        return out
    }

    private fun describe(raw: ManifestScan.Raw): String = when (raw) {
        is ManifestScan.Raw.Str -> ConfigResolver.quote(raw.value)
        is ManifestScan.Raw.Num -> raw.value.toString()
        is ManifestScan.Raw.StrList -> raw.values.joinToString(", ", "[", "]") { ConfigResolver.quote(it) }
        is ManifestScan.Raw.Table -> "{ ${raw.entries.keys.joinToString(", ")} }"
        is ManifestScan.Raw.Other -> raw.rendered
    }

    /**
     * The tool options for a command that resolves no other configuration
     * (`fmt`, `lsp`, `init`): only `[tool]` of the Mezze.toml at [root], env and
     * `--tool-opt` are read, and only their problems reported — the rest of the
     * manifest is not theirs to judge. Returns the options and the args with
     * every `--tool-opt` removed.
     */
    fun resolveAlone(root: File?, env: Map<String, String>, args: List<String>): Pair<List<Sourced<String>>, List<String>> {
        val flags = ConfigFlags.parse(args)
        val problems = mutableListOf<ConfigProblem>()
        problems += flags.problems.filter { it.key == ConfigFlags.TOOL }
        val toml = root?.let { File(it, "Mezze.toml") }?.takeIf { it.isFile }?.let { f ->
            val scan = ManifestScan.scan(f.readText())
            problems += scan.problems.filter { it.key == "tool" || it.key.startsWith("tool.") }
            scan.tool?.get("options")
        }
        val envValue = env[ENV]?.let { v ->
            if (v.isBlank()) {
                problems += ConfigProblem(ENV, Source.Env(ENV), ConfigResolver.quote(v), "is set but empty",
                    "unset it (`unset $ENV`) or give it a value")
                null
            } else Sourced(v, Source.Env(ENV))
        }
        val options = resolve(toml, envValue, flags.toolOpts, problems)
        if (problems.isNotEmpty()) throw ConfigError(problems)
        // Only `--tool-opt` is this path's to strip: every other argument stays as given.
        return options to stripToolFlags(args)
    }

    /** [args] without any `--tool-opt <opt>` / `--tool-opt=<opt>` before a `--`. */
    fun stripToolFlags(args: List<String>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a == "--") { out.addAll(args.subList(i, args.size)); break }
            when {
                a.startsWith("${ConfigFlags.TOOL}=") -> i++
                a == ConfigFlags.TOOL -> i += 2
                else -> { out += a; i++ }
            }
        }
        return out
    }

    /** What to do about [options] in a process started with [ownArgs] (its runtime arguments included). */
    sealed interface Plan {
        data object RunInPlace : Plan
        /** Run [executable] again with [runtimeArgs] before the original arguments. */
        data class Reexec(val runtimeArgs: List<String>) : Plan
    }

    /**
     * Pure. Run in place when there is nothing to apply, when this process is
     * already the re-run for exactly these options ([appliedMarker]), when it is
     * not a native executable (a JVM `mez` takes its options from its launcher),
     * or when every option is already among its own arguments.
     */
    fun planReexec(options: List<String>, isNative: Boolean, appliedMarker: String?, ownArgs: List<String>?): Plan {
        if (options.isEmpty() || !isNative) return Plan.RunInPlace
        if (appliedMarker == options.joinToString(" ")) return Plan.RunInPlace
        if (ownArgs != null && ownArgs.containsAll(options)) return Plan.RunInPlace
        return Plan.Reexec(options)
    }

    /**
     * Apply [options] by running this executable again with them, waiting for it
     * and exiting with its code — or return, to run in this process.
     */
    fun applyOrContinue(options: List<Sourced<String>>, args: List<String>) {
        val values = options.map { it.value }
        val isNative = System.getProperty("org.graalvm.nativeimage.imagecode") == "runtime"
        val own = runCatching { ProcessHandle.current().info().arguments().orElse(null)?.toList() }.getOrNull()
        when (val plan = planReexec(values, isNative, System.getenv(APPLIED_ENV), own)) {
            Plan.RunInPlace -> return
            is Plan.Reexec -> {
                val self = com.mezze.language.cli.MezzeHome.executable ?: return
                val code = com.mezze.language.cli.toolchain.ProxyDispatch.exec(
                    self, plan.runtimeArgs + args, env = mapOf(APPLIED_ENV to values.joinToString(" ")),
                )
                kotlin.system.exitProcess(code)
            }
        }
    }
}
