package com.mezze.language.cli.`package`

import com.akuleshov7.ktoml.Toml
import java.io.File

/**
 * CLI-side view of `[polyglot.*]` sections for `WireRunner` (JVM
 * classpath) and `BuildCommand`/`NativeBuildPath` (native-image build
 * inputs). The interpreter has its own reader
 * (`com.mezze.interpreter.polyglot.PolyglotManifest`) that
 * `EmbeddedExec` and `RuntimeServer` use at runtime — but the
 * BUILD-TIME native-image plumbing has to see the same config from the
 * CLI side, where :interpreter isn't on the compile classpath.
 *
 * mez knows no guest language: a project's languages are the ids of its
 * `[polyglot.<id>]` tables, and everything done for one comes from its
 * provider's `[polyglot.provider]` (see [ProviderSection]).
 */
object PolyglotResolver {

    /** One user-declared `[polyglot.<id>]`. */
    data class Language(val id: String, val packages: List<String>, val options: Map<String, String>)

    /**
     * The resolved shape of `[polyglot.*]` — the shared fields mirror the
     * interpreter's `ResolvedPolyglot`, kept in sync but not shared (the CLI
     * never links the interpreter). `PolyglotConfigContractTest` parses one
     * fixture through both resolvers and asserts every overlapping field agrees.
     */
    data class Resolved(
        /** Every `[polyglot.<id>]` but `jvm` / `provider`, by id. */
        val languages: Map<String, Language>,
        /** Absolute JVM classpath entries from `[polyglot.jvm].classpath`. */
        val jvmClasspath: List<String>,
        /** URL#sha256 JAR entries under `[polyglot.jvm].packages`. */
        val jvmPackages: List<String>,
        /** Universal `[jars]` map — `name → "url#sha256:hex64"`. */
        val jars: Map<String, String>,
        /** This manifest's own `[polyglot.provider]` (only in provider packages). */
        val provider: ProviderResolved?,
        /** The providers of the synced dependencies (`.deps/mezze/<dep>/`), by language. */
        val providers: Map<String, ProviderResolved>,
        /** Absolute path to the manifest directory. */
        val manifestDir: File?,
    ) {
        /** True when the project runs any guest language. */
        val hasGuests: Boolean get() = languages.isNotEmpty()

        /**
         * False when a declared language's provider says a full native build
         * must turn Truffle's runtime compilation off (`native_runtime_compilation = false`).
         */
        val nativeRuntimeCompilation: Boolean
            get() = languages.keys.none { providers[it]?.nativeRuntimeCompilation == false }

        companion object {
            val NONE = Resolved(
                languages = emptyMap(),
                jvmClasspath = emptyList(),
                jvmPackages = emptyList(),
                jars = emptyMap(),
                provider = null,
                providers = emptyMap(),
                manifestDir = null,
            )
        }
    }

    /** Resolved `[polyglot.provider]` — the four required fields non-null (validated). */
    data class ProviderResolved(
        val language: String,
        val install: String,
        val runtimeEnv: String,
        val runtimeDir: String,
        val nativeRuntimeCompilation: Boolean? = null,
        val launchers: Map<String, LauncherSpec> = emptyMap(),
        /** The provider package's directory (its `Mezze.toml` is there). */
        val dir: File? = null,
    )

    /**
     * Walk up from [startDir] looking for `Mezze.toml`, parse every
     * `[polyglot.*]` section, and return the resolved view. Every path
     * is absolute + canonical.
     *
     * Returns [Resolved.NONE] when no manifest exists or when parsing
     * fails — the caller decides whether that's OK; malformed manifests
     * should never crash the build path, the runtime will surface the
     * real error.
     */
    fun resolve(startDir: File): Resolved {
        val manifest = discover(startDir) ?: return Resolved.NONE
        val manifestDir = manifest.parentFile ?: File(".")
        val toml = try {
            Toml.decodeFromString(MezzeToml.serializer(), manifest.readText())
        } catch (_: Exception) {
            return Resolved.NONE
        }
        val poly = toml.polyglot
        return Resolved(
            languages = poly.languages.mapValues { (id, t) -> Language(id, t.packages, t.options) },
            jvmClasspath = poly.jvm?.classpath.orEmpty().map { resolvePath(it, manifestDir) },
            jvmPackages = poly.jvm?.packages.orEmpty(),
            jars = toml.jars,
            provider = poly.provider?.let { providerOf(it, manifestDir.absoluteFile) },
            providers = depProviders(manifestDir),
            manifestDir = manifestDir.absoluteFile,
        )
    }

    /** A provider section with its four required fields, or null. */
    fun providerOf(p: ProviderSection, dir: File?): ProviderResolved? { return ProviderResolved(
        language = p.language ?: return null,
        install = p.install ?: return null,
        runtimeEnv = p.runtimeEnv ?: return null,
        runtimeDir = p.runtimeDir ?: return null,
        nativeRuntimeCompilation = p.nativeRuntimeCompilation,
        launchers = p.launchers,
        dir = dir,
    ) }

    /** Every provider under `<projectRoot>/.deps/mezze/<dep>/Mezze.toml`, by language (first wins). */
    fun depProviders(projectRoot: File): Map<String, ProviderResolved> {
        val out = LinkedHashMap<String, ProviderResolved>()
        for (entry in File(projectRoot, ".deps/mezze").listFiles()?.sortedBy { it.name }.orEmpty()) {
            val f = File(entry, "Mezze.toml").takeIf { it.isFile } ?: continue
            val toml = try { Toml.decodeFromString(MezzeToml.serializer(), f.readText()) } catch (_: Exception) { continue }
            val p = toml.polyglot.provider?.let { providerOf(it, entry.absoluteFile) } ?: continue
            out.putIfAbsent(p.language, p)
        }
        return out
    }

    /**
     * Legacy accessor kept for `WireRunner` — returns just the JVM
     * classpath entries. New callers should use [resolve].
     */
    fun resolveJvmClasspath(startDir: File): List<String> =
        resolve(startDir).jvmClasspath

    /**
     * Nearest `Mezze.toml` at [startDir] or any ancestor. Kept in sync
     * with the interpreter-side walker so both agree on which manifest
     * a given cwd belongs to.
     */
    fun discover(startDir: File): File? {
        var cur: File? = try { startDir.absoluteFile.canonicalFile } catch (_: Exception) { startDir.absoluteFile }
        while (cur != null) {
            val candidate = File(cur, "Mezze.toml")
            if (candidate.isFile) return candidate
            cur = cur.parentFile
        }
        return null
    }

    /** Same rules as `PolyglotManifest.resolvePath` — kept in sync. */
    private fun resolvePath(raw: String, base: File): String {
        val expanded = when {
            raw == "~" -> System.getProperty("user.home")
            raw.startsWith("~/") -> System.getProperty("user.home") + raw.substring(1)
            raw.startsWith("\$HOME/") -> System.getProperty("user.home") + raw.substring(5)
            else -> raw
        }
        val f = File(expanded)
        val abs = if (f.isAbsolute) f else File(base, expanded)
        return try { abs.canonicalPath } catch (_: Exception) { abs.absolutePath }
    }
}
