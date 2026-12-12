package com.mezze.language.cli.config

import java.io.File

/**
 * `mez config` — the one place that explains configuration.
 *
 *     mez config                   every effective setting and where it came from
 *     mez config --app <name>      the same, for one app
 *     mez config explain <key>     what a key does, its default, an example
 *
 * Sources print as `default`, `Mezze.toml:<line>`, `env <NAME>` or `flag <--flag>`.
 */
object ConfigCommand {

    fun execute(args: List<String>, config: EffectiveConfig, out: (String) -> Unit = ::println) {
        val positional = args.filter { !it.startsWith("-") }
        when (positional.firstOrNull()) {
            null -> out(render(config, config.requestedApp?.value))
            "explain" -> {
                val key = positional.getOrNull(1)
                    ?: throw com.mezze.language.cli.MezzeCliError(
                        "`mez config explain` needs a key",
                        hint = "keys: ${KEYS.joinToString(", ") { it.key }}",
                    )
                out(explain(key))
            }
            else -> throw com.mezze.language.cli.MezzeCliError(
                "unknown `mez config` subcommand `${positional.first()}`",
                hint = "use `mez config`, `mez config --app <name>` or `mez config explain <key>`",
            )
        }
    }

    // ─── effective settings ───────────────────────────────────────────────

    fun render(config: EffectiveConfig, onlyApp: String?): String = buildString {
        val rows = mutableListOf<Triple<String, String, String>>()
        fun section(title: String) {
            flush(rows)
            if (isNotEmpty()) append('\n')
            append(title).append('\n')
        }
        append(if (config.projectRoot != null) "project  ${File(config.projectRoot, "Mezze.toml").path}\n"
            else "project  (no Mezze.toml here — showing global settings only)\n")
        append('\n')
        append("[paths]\n")
        val p = config.paths
        rows += Triple("store", p.store.value.path, p.store.source.label)
        rows += Triple("out", p.out.value.path, p.out.source.label)
        rows += Triple("deps", p.deps.value.path, p.deps.source.label)
        rows += Triple("home", p.home.value.path, p.home.source.label)

        // The tool's own options: for mez itself, not for the apps.
        section("[tool]")
        if (config.toolOptions.isEmpty()) {
            rows += Triple("options", "(none — built in: a young generation of up to ${ToolOptions.BUILT_IN_YOUNG})", "default")
        } else list(rows, "options", config.toolOptions)

        val apps = if (onlyApp != null) config.apps.filter { it.name.value == onlyApp } else config.apps
        for (app in apps) {
            section("[[app]] ${app.name.value}")
            rows += Triple("name", app.name.value, app.name.source.label)
            rows += Triple("path", app.path.value, app.path.source.label)
            rows += Triple("entry", app.entry.value, app.entry.source.label)
            list(rows, "jvm", app.jvm)
            rows += Triple("native.build", app.nativeBuild.value.word, app.nativeBuild.source.label)
            list(rows, "native.options", app.nativeOptions)
            if (app.engine.isEmpty()) rows += Triple("engine", "(none)", "default")
            else app.engine.entries.forEachIndexed { i, (k, v) ->
                rows += Triple(if (i == 0) "engine" else "", "$k=${v.value}", v.source.label)
            }
        }
        if (config.projectRoot != null && config.apps.isEmpty()) {
            flush(rows)
            append("\n(no [[app]] in Mezze.toml)\n")
        }
        flush(rows)
        append("\nexplain a key: mez config explain <key>   (keys: ${KEYS.joinToString(", ") { it.key }})")
    }

    private fun list(rows: MutableList<Triple<String, String, String>>, key: String, values: List<Sourced<String>>) {
        if (values.isEmpty()) { rows += Triple(key, "(none)", "default"); return }
        values.forEachIndexed { i, v -> rows += Triple(if (i == 0) key else "", v.value, v.source.label) }
    }

    private fun StringBuilder.flush(rows: MutableList<Triple<String, String, String>>) {
        if (rows.isEmpty()) return
        val w1 = rows.maxOf { it.first.length }
        val w2 = rows.maxOf { it.second.length }
        for ((k, v, s) in rows) {
            append("  ").append(k.padEnd(w1)).append("  ").append(v.padEnd(w2)).append("  ").append(s).append('\n')
        }
        rows.clear()
    }

    // ─── explain ──────────────────────────────────────────────────────────

    data class KeyDoc(
        val key: String,
        val where: String,
        val what: String,
        /** "required" for a key with no default. */
        val default: String,
        val example: String,
        val env: String? = null,
        val flag: String? = null,
    )

    val KEYS = listOf(
        KeyDoc("name", "[[app]]",
            "The app's name. Selects it with `--app <name>` and names its build output. " +
                "A lowercase letter, then lowercase letters, digits, `-` or `_`.",
            "required", "name = \"server\"", flag = "--app <name> (selects an app)"),
        KeyDoc("path", "[[app]]",
            "The app's .mz source file, relative to Mezze.toml.",
            "required", "path = \"src/server.mz\""),
        KeyDoc("entry", "[[app]]",
            "The function the app starts from. It must be defined in `path` and have type `{} -> {} <*>`.",
            "required", "entry = \"main\""),
        KeyDoc("jvm", "[[app]]",
            "Extra JVM options, one per string. They go into the jar launchers `mez build` writes " +
                "and into the JVM `mez dev` runs the app in. mez always adds the options the runtime " +
                "needs (module access, the vector module); it adds no tuning, CDS or heap cap of its own. " +
                "Later options win, so `--jvm-opt` beats MEZZE_JAVA_OPTS beats Mezze.toml. A built launcher " +
                "reads MEZZE_JAVA_OPTS when it runs.",
            "(none)", "jvm = [\"-XX:+UseZGC\", \"-Xmx2g\"]",
            env = "MEZZE_JAVA_OPTS=\"-Xmx2g -XX:+UseZGC\" (whitespace-separated)",
            flag = "--jvm-opt=<option> (repeatable)"),
        KeyDoc("native.build", "[[app]] native = { … }",
            "What `mez build --native` builds. \"quick\": your app on the standard prebuilt runtime that " +
                "ships with the toolchain; rebuilds in seconds and never runs native-image. \"full\": native-image " +
                "builds a runtime just for this app (about 77 s); it takes native.options, and the result can be " +
                "stripped and code-signed like any native executable. Both run at the same speed — the same " +
                "runtime, JIT included. Both skip an output that is already up to date.",
            "quick", "native = { build = \"full\" }",
            env = "MEZZE_NATIVE_BUILD=full", flag = "--native=full (plain --native: the configured build)"),
        KeyDoc("native.options", "[[app]] native = { … }",
            "Raw native-image options, appended after mez's own in a full build (so they win). They need " +
                "build = \"full\": a quick build does not run native-image.",
            "(none)", "native = { build = \"full\", options = [\"-march=native\"] }",
            env = "MEZZE_NATIVE_OPTS=\"-march=native\" (whitespace-separated)",
            flag = "--native-opt=<option> (repeatable)"),
        KeyDoc("engine", "[[app]]",
            "Truffle / polyglot engine options, for `mez dev` and for built jars and native binaries. " +
                "A key set by a higher layer replaces the lower one's. A built app also reads MEZZE_ENGINE_OPTS when it runs.",
            "(none)", "engine = { \"engine.Mode\" = \"latency\" }",
            env = "MEZZE_ENGINE_OPTS=\"engine.Mode=latency,engine.CompilerThreads=2\" (comma-separated)",
            flag = "--engine-opt engine.Mode=latency (repeatable)"),
        KeyDoc("tool.options", "[tool]",
            "Runtime options for the `mez` tool itself — check, fmt, the compile half of dev, the LSP — " +
                "not for your apps (those are `jvm`). The native mez is built to collect a young generation of up " +
                "to ${ToolOptions.BUILT_IN_YOUNG} when it is full; a larger one (`-Xmn1g`) collects a large project " +
                "less often at the cost of memory, `-Xmx` caps the heap. Heap sizes (`-Xms`, `-Xmx`, `-Xmn`, `-Xss`), " +
                "`-XX:` and `-D` options are accepted. " +
                "A native process's heap is fixed when it starts, so mez runs itself again with them (a few " +
                "milliseconds); passing them directly (`mez -Xms1g check`) does not. Later options win.",
            "(none)", "options = [\"-Xmn1g\"]",
            env = "MEZZE_TOOL_OPTS=\"-Xmn1g -Xmx4g\" (whitespace-separated)",
            flag = "--tool-opt=<option> (repeatable)"),
        KeyDoc("paths.store", "[paths]",
            "The project store: parsed, checked and compiled code, caches, run scratch. " +
                "Relative to Mezze.toml.",
            ".mez", "store = \".mez\"", env = "MEZZE_STORE_DIR", flag = "--store-dir=<dir>"),
        KeyDoc("paths.out", "[paths]",
            "Where `mez build` writes jars, launchers and native binaries. Relative to Mezze.toml.",
            ".build", "out = \"dist\"", env = "MEZZE_OUT_DIR", flag = "--out-dir=<dir>"),
        KeyDoc("paths.deps", "[paths]",
            "The dependency cache shared by all projects: downloaded packages, [maven] artifacts, github clones, jars.",
            "<home>/cache", "deps = \"~/.mezze/cache\"", env = "MEZZE_DEPS_DIR", flag = "--deps-dir=<dir>"),
        KeyDoc("paths.home", "[paths]",
            "mez's own home: installed toolchains and their native shells, GraalVM downloads, global settings.",
            "~/.mezze", "home = \"~/.mezze\"", env = "MEZZE_HOME", flag = "--mezze-home=<dir>"),
    )

    fun explain(raw: String): String {
        val key = raw.removePrefix("app.").removePrefix("[[app]].").let {
            if (it in listOf("store", "out", "deps", "home")) "paths.$it" else it
        }.let { if (it == "native") "native.build" else if (it == "tool") "tool.options" else it }
        val doc = KEYS.find { it.key == key }
            ?: throw com.mezze.language.cli.MezzeCliError(
                "unknown configuration key `$raw`",
                hint = (Suggest.closest(key, KEYS.map { it.key })?.let { "did you mean `$it`? " } ?: "") +
                    "keys: ${KEYS.joinToString(", ") { it.key }}",
            )
        return buildString {
            append(doc.key).append("   (in ").append(doc.where).append(")\n\n")
            append("  ").append(doc.what).append("\n\n")
            append("  default  ").append(doc.default).append('\n')
            append("  example  ").append(doc.example).append('\n')
            doc.env?.let { append("  env      ").append(it).append('\n') }
            doc.flag?.let { append("  flag     ").append(it).append('\n') }
            append("\n  precedence: flag > env > Mezze.toml > default")
        }
    }
}
