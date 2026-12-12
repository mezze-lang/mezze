package com.mezze.language.cli.config

import java.io.File

/**
 * Where one configuration value came from. Precedence, highest first:
 * [Flag] > [Env] > [Toml] > [Default]. `mez config` prints [label] next to
 * every effective value, and every validation problem names its source.
 */
sealed interface Source {
    val label: String

    /** Built into mez. */
    data object Default : Source { override val label = "default" }

    /** `Mezze.toml:<line>`. */
    data class Toml(val line: Int) : Source { override val label = "Mezze.toml:$line" }

    /** An environment variable. */
    data class Env(val name: String) : Source { override val label = "env $name" }

    /** A command-line flag, spelled as the user wrote its name (`--out-dir`, `--native`). */
    data class Flag(val flag: String) : Source { override val label = "flag $flag" }
}

/** A value together with the [Source] that set it. */
data class Sourced<out T>(val value: T, val source: Source)

/**
 * One thing wrong with the configuration. Every problem names the [key], the
 * [source] it came from and the bad [value] (null when the key is missing), says
 * what is wrong ([message]) and, where there is one, how to fix it ([fix]).
 */
data class ConfigProblem(
    /** The key as a user would write it: `entry`, `native.build`, `paths.out`, `MEZZE_OUT_DIR`, `--app`. */
    val key: String,
    val source: Source,
    /** The offending value, rendered as written (a string is shown quoted). Null for "missing". */
    val value: String?,
    val message: String,
    val fix: String? = null,
    /** `[[app]] "server"` for a per-app key; null for project-wide keys. */
    val scope: String? = null,
)

/**
 * The configuration is invalid. Carries EVERY problem found, so one run reports
 * them all instead of one per attempt. The top-level boundary in `main` renders
 * it with [ConfigReport.render].
 */
class ConfigError(val problems: List<ConfigProblem>) : com.mezze.language.cli.MezzeCliError(
    ConfigReport.render(problems, color = false),
)

/** The four project/global locations (`[paths]`). Every path is absolute. */
data class EffectivePaths(
    /** Project store — `.mez` next to Mezze.toml by default. */
    val store: Sourced<File>,
    /** Build output (jars, launchers, native binaries) — `.build` by default. */
    val out: Sourced<File>,
    /** Shared dependency cache (maven, git clones, fetched packages + jars) — `<home>/cache`. */
    val deps: Sourced<File>,
    /** Toolchains, shells, settings — `~/.mezze`. */
    val home: Sourced<File>,
)

/**
 * One `[[app]]`, with every optional key filled in from the layers below it.
 *
 * List-valued settings ([jvm], [nativeOptions]) keep EVERY layer in precedence
 * order, lowest first (Mezze.toml, then env, then flags), because they are
 * passed on together and the tool that reads them lets the later one win
 * (`-Xmx1g … -Xmx2g` runs with 2g). [engineEntries] likewise keeps every layer;
 * [engine] is the merged view, where a higher layer replaces a lower layer's
 * value for the same key.
 */
data class EffectiveApp(
    val name: Sourced<String>,
    val path: Sourced<String>,
    val entry: Sourced<String>,
    val jvm: List<Sourced<String>>,
    val nativeBuild: Sourced<NativeBuild>,
    val nativeOptions: List<Sourced<String>>,
    /** Every engine option from every layer, lowest layer first. */
    val engineEntries: List<Pair<String, Sourced<String>>>,
) {
    /** The merged engine options: for each key, the highest layer's value. */
    val engine: Map<String, Sourced<String>>
        get() = LinkedHashMap<String, Sourced<String>>().also { m -> for ((k, v) in engineEntries) { m.remove(k); m[k] = v } }

    /** [jvm] values set by Mezze.toml. */
    val jvmFromToml: List<String> get() = jvm.filter { it.source is Source.Toml }.map { it.value }
    /** [jvm] values set by `--jvm-opt`. */
    val jvmFromFlags: List<String> get() = jvm.filter { it.source is Source.Flag }.map { it.value }
    /** Engine options set by Mezze.toml (a built app bakes these, below the runtime env). */
    val engineFromToml: Map<String, String> get() = layer { it is Source.Toml }
    /** Engine options set by `--engine-opt` (a built app bakes these, above the runtime env). */
    val engineFromFlags: Map<String, String> get() = layer { it is Source.Flag }

    private fun layer(p: (Source) -> Boolean): Map<String, String> =
        LinkedHashMap<String, String>().also { m -> for ((k, v) in engineEntries) if (p(v.source)) m[k] = v.value }
}

/** Everything `mez` resolved for this invocation. */
data class EffectiveConfig(
    /** The directory holding Mezze.toml, or null when there is no project. */
    val projectRoot: File?,
    val paths: EffectivePaths,
    /** Every `[[app]]`, in file order. */
    val apps: List<EffectiveApp>,
    /** `--app <name>` if given. */
    val requestedApp: Sourced<String>?,
    /** The env + flag JVM options — what a program that is not one of [apps] (a `mez exec <file>` script) runs with. */
    val sharedJvm: List<Sourced<String>> = emptyList(),
    /** The env + flag engine options, likewise. */
    val sharedEngine: List<Pair<String, Sourced<String>>> = emptyList(),
    /**
     * Runtime options for the `mez` tool itself — `[tool] options`, then
     * MEZZE_TOOL_OPTS, then `--tool-opt`, lowest first (later wins). Not for
     * apps: those are `jvm` / MEZZE_JAVA_OPTS. See [ToolOptions].
     */
    val toolOptions: List<Sourced<String>> = emptyList(),
) {
    /**
     * JVM options and merged engine options for running [appName] (or, when it
     * names no app — a standalone script — only the env and flag layers).
     */
    fun runtimeFor(appName: String?): Pair<List<String>, Map<String, String>> {
        val app = appName?.let { app(it) }
        if (app != null) return app.jvm.map { it.value } to app.engine.mapValues { it.value.value }
        val engine = LinkedHashMap<String, String>()
        for ((k, v) in sharedEngine) { engine.remove(k); engine[k] = v.value }
        return sharedJvm.map { it.value } to engine
    }

    /** The app a command acts on: `--app`, else the first `[[app]]`. */
    val selectedApp: EffectiveApp?
        get() = requestedApp?.let { r -> apps.find { it.name.value == r.value } } ?: apps.firstOrNull()

    fun app(name: String): EffectiveApp? = apps.find { it.name.value == name }
}

/**
 * What `mez build --native` builds. Both run at the same speed: they are the same
 * runtime, Truffle JIT included, running the same app.
 *
 *  - [QUICK] (the default): the app appended to the standard prebuilt runtime
 *    that ships with the toolchain. Rebuilds in seconds, never runs native-image.
 *  - [FULL]: native-image builds a runtime just for this app (~77 s). It takes
 *    `native.options`, and the result is an ordinary native executable that can
 *    be stripped and code-signed like any other.
 */
enum class NativeBuild(val word: String) {
    QUICK("quick"),
    FULL("full");

    companion object {
        val WORDS: List<String> = entries.map { it.word }
        fun of(word: String): NativeBuild? = entries.firstOrNull { it.word == word }
    }
}
