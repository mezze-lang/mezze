package com.mezze.interpreter.polyglot

import java.io.File

/**
 * Runtime-side reader for the `[polyglot.*]` sections of `Mezze.toml`.
 *
 * mez knows NO guest language. Everything language-specific is DECLARED:
 *
 *  - by the user project: `[polyglot.<id>]` opts the run in to the Truffle
 *    language `<id>` (whatever id the language's own jars register), with
 *    `packages` for its provider to install and `[polyglot.<id>.options]`
 *    (`Key = "value"`, applied as `<id>.Key`);
 *  - by the PROVIDER package of that language (its `[polyglot.provider]`,
 *    found under `.deps/mezze/<dep>/Mezze.toml`): the context options it
 *    needs (`[polyglot.provider.options]`, and
 *    `[polyglot.provider.options_if_installed]`, applied only when its
 *    `runtime_dir` exists), how a bare expression is evaluated
 *    (`[polyglot.provider.eval]`), and on which OSes a `mez dev` reload must
 *    keep the context (`keep_context_on`).
 *
 * `[polyglot.jvm]` is not a guest language: it is the host JVM's own classpath.
 *
 * Kept out of the CLI's `MezzeToml.kt` (ktoml) because interpreter code —
 * `EmbeddedExec` (native binary / built jar) and `RuntimeServer` (wire child) —
 * must read this at runtime without pulling in ktoml. The CLI's
 * `PolyglotResolver` reads the same tables; `PolyglotConfigContractTest`
 * keeps the two in step.
 */
data class ResolvedPolyglot(
    /** Every `[polyglot.<id>]` the manifest declares (not `jvm`, not `provider`), in file order. */
    val languages: Map<String, GuestLanguage> = emptyMap(),
    /** Absolute JVM classpath entries appended before spawning the wire child. */
    val jvmClasspath: List<String> = emptyList(),
    /** URL#sha256 JAR entries under `[polyglot.jvm].packages` — verified/fetched by `mez sync`. */
    val jvmPackages: List<String> = emptyList(),
    /** This manifest's OWN `[polyglot.provider]` (a provider package); null in a user project. */
    val provider: ResolvedProvider? = null,
    /**
     * The providers of the project's dependencies, by the language they
     * declare — read from `.deps/mezze/<dep>/Mezze.toml`, or from a shipped
     * binary's `<stem>-polyglot/<id>/` sidecar.
     */
    val providers: Map<String, ResolvedProvider> = emptyMap(),
    /** Universal `[jars]` map — `name → "url#sha256:hex64"`. */
    val jars: Map<String, String> = emptyMap(),
) {
    companion object {
        val NONE = ResolvedPolyglot()

        /** The tables under `[polyglot]` that are not guest languages. */
        val RESERVED = setOf("jvm", "provider")
    }
}

/** One user-declared guest language. */
data class GuestLanguage(
    /** The Truffle language id — the `<id>` of `[polyglot.<id>]`. */
    val id: String,
    /** Specifiers the language's provider installs (`mez sync`). */
    val packages: List<String> = emptyList(),
    /** `[polyglot.<id>.options]` as written: keys WITHOUT the `<id>.` prefix. */
    val options: Map<String, String> = emptyMap(),
)

/** A provider package's `[polyglot.provider]`. See [ResolvedPolyglot.providers]. */
data class ResolvedProvider(
    /** The Truffle language id this provider supplies. */
    val language: String,
    /** Shell install template. */
    val install: String,
    /** Env-var the runtime sets to the resolved install dir. */
    val runtimeEnv: String,
    /** Dir where installed packages land: relative to the project root, or absolute (a sidecar). */
    val runtimeDir: String,
    /** `[polyglot.provider.options]`: full option keys (`<id>.<Option>`), values may hold `{runtime_dir}`. */
    val options: Map<String, String> = emptyMap(),
    /** `[polyglot.provider.options_if_installed]`: as [options], applied only when `runtime_dir` exists. */
    val optionsIfInstalled: Map<String, String> = emptyMap(),
    /** `[polyglot.provider.eval] wrap`: the source an expression is evaluated as, with `{source}`. */
    val evalWrap: String? = null,
    /** `[polyglot.provider.eval] result`: the member of the evaluated value that holds the result. */
    val evalResult: String? = null,
    /** OSes (`linux` / `macos` / `windows`) where a `mez dev` reload keeps the guest's context. */
    val keepContextOn: List<String> = emptyList(),
    /** `shared_context = true`: evaluate in the ambient context, not a per-thread inner one. */
    val sharedContext: Boolean = false,
)

/** How a provider evaluates a bare expression ([ResolvedProvider.evalWrap]). */
data class EvalWrapper(val wrap: String, val result: String?)

/**
 * The guest setup a runtime builds its Context from: the languages to enable,
 * each one's options, its eval wrapper, and the ones a reload must not replace.
 */
data class GuestSetup(
    val languages: List<String>,
    /** `languageId → {fullOptionKey → value}` — provider options, then the user's (which win). */
    val options: Map<String, Map<String, String>>,
    val evalWrappers: Map<String, EvalWrapper>,
    /** Languages whose provider keeps the context across reloads on THIS OS. */
    val keepContext: Set<String>,
    /** Declared but not installed on this engine. */
    val missing: List<String>,
    /** Languages whose provider declares `shared_context = true`. */
    val sharedContext: Set<String> = emptySet(),
)

object PolyglotManifest {

    /** Filename of the manifest we walk up looking for. */
    private const val MANIFEST_NAME = "Mezze.toml"

    /** A shipped binary's polyglot sidecar: `<stem>-polyglot/<id>/{Mezze.toml,runtime/}`. */
    const val SIDECAR_SUFFIX = "-polyglot"
    const val SIDECAR_RUNTIME = "runtime"

    /** The tokens an option value may hold. */
    val OPTION_TOKENS = setOf("{runtime_dir}", "{project}")

    /**
     * Find the nearest `Mezze.toml` at [startDir] or any ancestor. Returns
     * null when no ancestor holds one (walked all the way to filesystem root).
     */
    fun discover(startDir: File): File? {
        var cur: File? = startDir.absoluteFile.canonicalFile
        while (cur != null) {
            val candidate = File(cur, MANIFEST_NAME)
            if (candidate.isFile) return candidate
            cur = cur.parentFile
        }
        return null
    }

    /**
     * Read + parse + resolve, with the providers of the project's synced
     * dependencies. [ResolvedPolyglot.NONE] when no manifest exists in the
     * ancestor chain.
     */
    fun load(startDir: File): ResolvedPolyglot {
        val manifest = discover(startDir) ?: return ResolvedPolyglot.NONE
        return loadFrom(manifest)
    }

    /** Read + parse + resolve against an explicit manifest file. */
    fun loadFrom(manifest: File): ResolvedPolyglot {
        val text = try { manifest.readText() } catch (_: Exception) { return ResolvedPolyglot.NONE }
        val dir = manifest.absoluteFile.parentFile ?: File(".").absoluteFile
        return resolve(parse(text), dir).copy(providers = depProviders(dir))
    }

    /**
     * Every provider under `<projectRoot>/.deps/mezze/<dep>/Mezze.toml`, by the
     * language it declares. The first one wins when two claim one language
     * (`mez sync` refuses that graph, so a synced project has one).
     */
    fun depProviders(projectRoot: File): Map<String, ResolvedProvider> {
        val entries = File(projectRoot, ".deps/mezze").listFiles()?.sortedBy { it.name } ?: return emptyMap()
        val out = LinkedHashMap<String, ResolvedProvider>()
        for (entry in entries) {
            val f = File(entry, MANIFEST_NAME)
            if (!f.isFile) continue
            val text = try { f.readText() } catch (_: Exception) { continue }
            val prov = try { resolveProvider(parse(text).provider) } catch (_: Exception) { null } ?: continue
            out.putIfAbsent(prov.language, prov)
        }
        return out
    }

    /**
     * As [load], but for a binary or jar that may have been shipped outside its
     * build tree: an explicit `Mezze.toml` in the ancestor chain of [cwd] wins
     * (developers `cd project && ./binary` to iterate against a live install);
     * otherwise the sidecars next to [selfExe] — what `NativeBuildPath`
     * writes — take effect, so the shipped binary works from any cwd:
     *
     *   - `<stem>-polyglot/<id>/` — one per declared language; holding its
     *     provider's `Mezze.toml` and that provider's `runtime_dir` as `runtime/`;
     *   - `<stem>-jvm/` — JVM classpath jars.
     */
    fun loadForBinary(cwd: File, selfExe: File?): ResolvedPolyglot {
        val fromManifest = load(cwd)
        if (fromManifest != ResolvedPolyglot.NONE) return fromManifest
        return sidecarLookup(selfExe)
    }

    /** The sidecars next to [selfExe]; [ResolvedPolyglot.NONE] when there are none. */
    fun sidecarLookup(selfExe: File?): ResolvedPolyglot {
        if (selfExe == null) return ResolvedPolyglot.NONE
        val parent = selfExe.parentFile ?: return ResolvedPolyglot.NONE
        val stem = selfExe.nameWithoutExtension.takeIf { it.isNotEmpty() } ?: selfExe.name

        val languages = LinkedHashMap<String, GuestLanguage>()
        val providers = LinkedHashMap<String, ResolvedProvider>()
        File(parent, "$stem$SIDECAR_SUFFIX").listFiles { f -> f.isDirectory }?.sortedBy { it.name }?.forEach { dir ->
            val id = dir.name
            languages[id] = GuestLanguage(id)
            val manifest = File(dir, MANIFEST_NAME)
            val prov = if (manifest.isFile) {
                try { resolveProvider(parse(manifest.readText()).provider) } catch (_: Exception) { null }
            } else null
            if (prov != null) providers[id] = prov.copy(runtimeDir = canonical(File(dir, SIDECAR_RUNTIME)))
        }

        val jvmClasspath = File(parent, "$stem-jvm").listFiles { f -> f.isFile && f.name.endsWith(".jar") }
            ?.sortedBy { it.name }?.map { canonical(it) }.orEmpty()

        if (languages.isEmpty() && jvmClasspath.isEmpty()) return ResolvedPolyglot.NONE
        return ResolvedPolyglot(languages = languages, jvmClasspath = jvmClasspath, providers = providers)
    }

    /**
     * What a runtime builds its Context from: every declared language that is
     * [installed] on the engine, with its provider's options (tokens expanded,
     * `options_if_installed` only when the runtime dir exists), then the user's
     * `[polyglot.<id>.options]` over them.
     */
    fun guestSetup(polyglot: ResolvedPolyglot, projectRoot: File, installed: Set<String>, osName: String = currentOs()): GuestSetup {
        val requested = polyglot.languages.keys.toList()
        val enabled = requested.filter { it in installed }
        val options = LinkedHashMap<String, Map<String, String>>()
        val wrappers = LinkedHashMap<String, EvalWrapper>()
        val keep = LinkedHashSet<String>()
        val shared = LinkedHashSet<String>()
        for (id in enabled) {
            val opts = LinkedHashMap<String, String>()
            val prov = polyglot.providers[id]
            if (prov != null) {
                val dir = runtimeDir(prov, projectRoot)
                for ((k, v) in prov.options) opts[k] = expand(v, dir, projectRoot)
                if (File(dir).isDirectory) for ((k, v) in prov.optionsIfInstalled) opts[k] = expand(v, dir, projectRoot)
                prov.evalWrap?.let { wrappers[id] = EvalWrapper(it, prov.evalResult) }
                if (osName in prov.keepContextOn) keep += id
                if (prov.sharedContext) shared += id
            }
            for ((k, v) in polyglot.languages.getValue(id).options) opts["$id.$k"] = v
            if (opts.isNotEmpty()) options[id] = opts
        }
        return GuestSetup(enabled, options, wrappers, keep, requested - enabled.toSet(), shared)
    }

    /** The absolute runtime dir of [prov] for the project at [projectRoot]. */
    fun runtimeDir(prov: ResolvedProvider, projectRoot: File): String = resolvePath(prov.runtimeDir, projectRoot.absoluteFile)

    private fun expand(v: String, runtimeDir: String, projectRoot: File): String =
        v.replace("{runtime_dir}", runtimeDir).replace("{project}", canonical(projectRoot))

    /** `linux`, `macos`, `windows`, or the JVM's os.name lowercased — the words `keep_context_on` uses. */
    fun currentOs(): String {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        return when {
            os.startsWith("mac") || os.contains("darwin") -> "macos"
            os.startsWith("windows") -> "windows"
            os.startsWith("linux") -> "linux"
            else -> os
        }
    }

    /**
     * Parse `[polyglot.*]` sections out of [tomlText]. Public for tests;
     * production code goes through [load] / [loadFrom].
     */
    fun parse(tomlText: String): PolyglotSections {
        val p = MiniTomlParser(tomlText)
        p.parse()
        return PolyglotSections(
            languages = p.languages.mapValues { (id, raw) -> RawLanguage(id, raw.packages.toList(), raw.options.toMap()) },
            jvmClasspath = p.jvmClasspath.toList(),
            jvmPackages = p.jvmPackages.toList(),
            provider = p.provider.takeIf { p.providerSeen },
            jars = p.jars.toMap(),
        )
    }

    /** Resolve raw section values against [manifestDir]. */
    fun resolve(sections: PolyglotSections, manifestDir: File): ResolvedPolyglot {
        val base = manifestDir.absoluteFile
        return ResolvedPolyglot(
            languages = sections.languages.mapValues { (id, raw) -> GuestLanguage(id, raw.packages, raw.options) },
            jvmClasspath = sections.jvmClasspath.map { resolvePath(it, base) },
            jvmPackages = sections.jvmPackages,
            provider = resolveProvider(sections.provider),
            jars = sections.jars,
        )
    }

    /**
     * A provider is used only when every required field is present; the CLI
     * validator rejects partial ones with a source-location error, so a real
     * sync never produces one.
     */
    private fun resolveProvider(raw: RawProviderSection?): ResolvedProvider? {
        raw ?: return null
        return ResolvedProvider(
            language = raw.language ?: return null,
            install = raw.install ?: return null,
            runtimeEnv = raw.runtimeEnv ?: return null,
            runtimeDir = raw.runtimeDir ?: return null,
            options = raw.options,
            optionsIfInstalled = raw.optionsIfInstalled,
            evalWrap = raw.evalWrap,
            evalResult = raw.evalResult,
            keepContextOn = raw.keepContextOn,
            sharedContext = raw.sharedContext,
        )
    }

    private fun canonical(f: File): String = try { f.canonicalPath } catch (_: Exception) { f.absolutePath }

    /** Expand `~` / `~/…` and resolve relative paths against [base]. */
    private fun resolvePath(raw: String, base: File): String {
        val expanded = when {
            raw == "~" -> System.getProperty("user.home")
            raw.startsWith("~/") -> System.getProperty("user.home") + raw.substring(1)
            raw.startsWith("\$HOME/") -> System.getProperty("user.home") + raw.substring(5)
            else -> raw
        }
        val f = File(expanded)
        return canonical(if (f.isAbsolute) f else File(base, expanded))
    }
}

/** Raw `[polyglot.*]` values as they appeared in the TOML — no path resolution. */
data class PolyglotSections(
    val languages: Map<String, RawLanguage> = emptyMap(),
    val jvmClasspath: List<String> = emptyList(),
    val jvmPackages: List<String> = emptyList(),
    val provider: RawProviderSection? = null,
    val jars: Map<String, String> = emptyMap(),
)

data class RawLanguage(val id: String, val packages: List<String>, val options: Map<String, String>)

/** `[polyglot.provider]` values as written — before validation. */
data class RawProviderSection(
    var language: String? = null,
    var install: String? = null,
    var runtimeEnv: String? = null,
    var runtimeDir: String? = null,
    val options: LinkedHashMap<String, String> = LinkedHashMap(),
    val optionsIfInstalled: LinkedHashMap<String, String> = LinkedHashMap(),
    var evalWrap: String? = null,
    var evalResult: String? = null,
    var keepContextOn: List<String> = emptyList(),
    var sharedContext: Boolean = false,
)

/**
 * Minimal TOML reader — table headers, string values, string arrays.
 * Only tracks what `[polyglot.*]` sections need; every other table
 * / dotted key / value shape is skipped without error so this stays
 * robust to whatever else lives in the manifest (package, app, deps).
 *
 * Not a compliant TOML parser: it deliberately doesn't understand
 * inline tables, dates, integers, multi-line strings, etc.
 */
private class MiniTomlParser(private val text: String) {
    class Lang { val packages = mutableListOf<String>(); val options = LinkedHashMap<String, String>() }

    val languages = LinkedHashMap<String, Lang>()
    val jvmClasspath = mutableListOf<String>()
    val jvmPackages = mutableListOf<String>()
    var providerSeen = false
    val provider = RawProviderSection()
    val jars = LinkedHashMap<String, String>()

    private sealed interface Section {
        data object Outside : Section
        data class Language(val lang: Lang) : Section
        data class LanguageOptions(val lang: Lang) : Section
        data object Jvm : Section
        data object Provider : Section
        data object ProviderOptions : Section
        data object ProviderOptionsIfInstalled : Section
        data object ProviderEval : Section
        data object Jars : Section
    }

    private fun lang(id: String) = languages.getOrPut(id) { Lang() }

    private fun sectionFor(header: String): Section {
        if (header == "jars") return Section.Jars
        if (!header.startsWith("polyglot.")) return Section.Outside
        val parts = header.removePrefix("polyglot.").split('.').map { it.trim().trim('"') }
        return when {
            parts == listOf("jvm") -> Section.Jvm
            parts[0] == "provider" -> {
                providerSeen = true
                when (parts.drop(1)) {
                    emptyList<String>() -> Section.Provider
                    listOf("options") -> Section.ProviderOptions
                    listOf("options_if_installed") -> Section.ProviderOptionsIfInstalled
                    listOf("eval") -> Section.ProviderEval
                    else -> Section.Outside  // launchers, install_hints: the CLI's
                }
            }
            parts[0] == "jvm" -> Section.Outside
            parts.size == 1 -> Section.Language(lang(parts[0]))
            parts.size == 2 && parts[1] == "options" -> Section.LanguageOptions(lang(parts[0]))
            else -> Section.Outside
        }
    }

    fun parse() {
        var section: Section = Section.Outside
        var pending: String? = null  // continuation buffer for multi-line arrays

        for (rawLine in text.lines()) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue

            if (pending != null) {
                pending += " " + line
                if (line.contains(']')) {
                    handleAssignment(pending!!, section)
                    pending = null
                }
                continue
            }

            if (line.startsWith("[") && line.endsWith("]") && !line.startsWith("[[")) {
                section = sectionFor(line.substring(1, line.length - 1).trim())
                continue
            }
            if (line.startsWith("[[")) { section = Section.Outside; continue }

            if (section == Section.Outside) continue

            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val rhs = line.substring(eq + 1).trim()
            if (rhs.startsWith("[") && !rhs.contains(']')) {
                pending = line
                continue
            }
            handleAssignment(line, section)
        }
    }

    private fun handleAssignment(line: String, section: Section) {
        val eq = line.indexOf('=')
        if (eq <= 0) return
        val key = line.substring(0, eq).trim().trim('"')
        val rhs = line.substring(eq + 1).trim()

        when (section) {
            is Section.Language -> if (key == "packages") section.lang.packages.addAll(parseStringArray(rhs))
            is Section.LanguageOptions -> parseString(rhs)?.let { section.lang.options[key] = it }
            Section.Jvm -> when (key) {
                "classpath" -> jvmClasspath.addAll(parseStringArray(rhs))
                "packages" -> jvmPackages.addAll(parseStringArray(rhs))
            }
            Section.Provider -> when (key) {
                "keep_context_on" -> provider.keepContextOn = parseStringArray(rhs)
                "shared_context" -> provider.sharedContext = rhs.substringBefore('#').trim() == "true"
                else -> {
                    val v = parseString(rhs) ?: return
                    when (key) {
                        "language" -> provider.language = v
                        "install" -> provider.install = v
                        "runtime_env" -> provider.runtimeEnv = v
                        "runtime_dir" -> provider.runtimeDir = v
                    }
                }
            }
            Section.ProviderOptions -> parseString(rhs)?.let { provider.options[key] = it }
            Section.ProviderOptionsIfInstalled -> parseString(rhs)?.let { provider.optionsIfInstalled[key] = it }
            Section.ProviderEval -> {
                val v = parseString(rhs) ?: return
                when (key) {
                    "wrap" -> provider.evalWrap = v
                    "result" -> provider.evalResult = v
                }
            }
            Section.Jars -> parseString(rhs)?.let { jars[key] = it }
            Section.Outside -> Unit
        }
    }

    private fun stripComment(line: String): String {
        // Strip `#` comments except inside a "..." string.
        val sb = StringBuilder()
        var inStr = false
        var prev = ' '
        for (ch in line) {
            if (ch == '"' && prev != '\\') { inStr = !inStr; sb.append(ch); prev = ch; continue }
            if (ch == '#' && !inStr) break
            sb.append(ch)
            prev = ch
        }
        return sb.toString()
    }

    /** Parse a TOML basic string `"..."` (or literal `'...'`). Returns null if malformed. */
    private fun parseString(raw: String): String? {
        val s = raw.trim()
        if (s.length >= 2 && s.startsWith('\'') && s.endsWith('\'')) return s.substring(1, s.length - 1)
        if (s.length < 2 || !s.startsWith('"') || !s.endsWith('"')) return null
        val inner = s.substring(1, s.length - 1)
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val c = inner[i]
            if (c == '\\' && i + 1 < inner.length) {
                when (val next = inner[i + 1]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    '\\' -> sb.append('\\')
                    '"' -> sb.append('"')
                    else -> { sb.append(c); sb.append(next) }
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** Parse `["a", "b", ...]`. Whitespace / trailing commas tolerated. */
    private fun parseStringArray(raw: String): List<String> {
        val s = raw.trim()
        if (!s.startsWith("[") || !s.endsWith("]")) return emptyList()
        val inner = s.substring(1, s.length - 1)
        val out = mutableListOf<String>()
        var i = 0
        while (i < inner.length) {
            while (i < inner.length && (inner[i].isWhitespace() || inner[i] == ',')) i++
            if (i >= inner.length) break
            if (inner[i] != '"') { i++; continue }
            val end = inner.indexOf('"', i + 1)
            if (end < 0) break
            out.add(inner.substring(i + 1, end))
            i = end + 1
        }
        return out
    }
}
