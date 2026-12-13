package com.mezze.language.cli.`package`

/**
 * Second commit — schema validation for `[polyglot.*]` and `[jars]`.
 *
 * ktoml (via kotlinx-serialization) catches structural errors — a table
 * where a value is expected, a missing required field on a data class,
 * etc. — but not the *semantic* rules we care about here:
 *
 *   - `[polyglot.<lang>].packages` MUST be a list of non-empty strings.
 *   - `[polyglot.provider].install` MUST contain the `{packages}` and
 *     `{dest}` placeholders.
 *   - `[jars]` entry values MUST look like `<url>#sha256:<64hex>`.
 *   - `[polyglot.provider]` requires every field when the section is
 *     declared at all — no half-populated blocks.
 *   - `[polyglot.<lang>].packages` declared without a matching provider
 *     under `[dependencies]` is a cross-check failure at sync time
 *     (surfaced by the caller via [ValidatorReport.crossCheck]).
 *
 * Every failure carries a field-path (e.g. `[polyglot.provider].install`)
 * and, where the raw TOML text is available, a line index. The validator
 * accumulates every failure it finds rather than short-circuiting on the
 * first one, so users see all problems in a single sync run.
 */
object PolyglotValidator {

    /** Where a failure lives, for diagnostics. */
    data class Location(
        /** Field path — the human-readable "coordinate" the message shows. */
        val fieldPath: String,
        /** 1-based line number when we could locate the field; -1 otherwise. */
        val line: Int = -1,
    ) {
        fun render(): String = if (line > 0) "$fieldPath (line $line)" else fieldPath
    }

    /** One structured error. */
    data class Error(
        val location: Location,
        val message: String,
        /** Optional "did you mean X?" hint. */
        val hint: String? = null,
    ) {
        fun render(): String =
            buildString {
                append("Mezze.toml: ")
                append(location.render())
                append(": ")
                append(message)
                if (hint != null) {
                    append(" — did you mean '").append(hint).append("'?")
                }
            }
    }

    /** Result of one validation pass. */
    data class Report(val errors: List<Error>) {
        val ok: Boolean get() = errors.isEmpty()
        fun renderAll(): String = errors.joinToString("\n") { it.render() }
    }

    /**
     * Validate a parsed [toml]. [rawText] is optional — when provided the
     * validator uses it to attach line numbers to each error via a
     * simple substring-match; when null (e.g. tests using the data-class
     * form directly), line numbers stay -1 and the messages carry only
     * the field path.
     *
     * [providerLanguagesInDeps] is the set of provider languages the caller
     * has already resolved from `[dependencies]` (e.g. mezze-python →
     * "python"). Used for the cross-check that a `[polyglot.<lang>]`
     * block declaring `packages` also has a matching provider on the
     * dep list — see [Error]s tagged `no provider found`.
     */
    fun validate(
        toml: MezzeToml,
        rawText: String? = null,
        providerLanguagesInDeps: Set<String> = emptySet(),
        /** False: skip the up-front "packages but no provider" check (sync checks the resolved graph instead). */
        crossCheck: Boolean = true,
        /** False: skip install `{packages}`/`{dest}` presence — a dependency's provider is checked for the contract's tokens only. */
        requirePlaceholders: Boolean = true,
    ): Report {
        val errors = mutableListOf<Error>()
        val lineIndex = rawText?.let { buildLineIndex(it) }

        // ─── Per-language `packages` shape ─────────────────
        for ((lang, t) in toml.polyglot.orEmpty()) {
            if (lang != "provider") validatePackages(lang, t.packages, errors, lineIndex)
        }

        // ─── `[polyglot.provider]` completeness + install template ────
        toml.polyglot?.provider?.let { p -> validateProvider(p, errors, lineIndex, requirePlaceholders) }

        // ─── `[jars]` URL shape ─────────────────────────────
        toml.jars.forEach { (name, spec) -> validateJarSpec(name, spec, errors, lineIndex) }

        // ─── `[maven]` coord shape + `[[maven-repo]]` shape ───────
        // Use `mavenNormalized` — ktoml keeps the quoted-key wrappers as
        // part of the raw key, and the validator's user-facing error
        // paths should show the unquoted form.
        toml.mavenNormalized.forEach { (key, version) -> validateMavenEntry(key, version, errors, lineIndex) }
        validateMavenRepos(toml.mavenRepos, errors, lineIndex)

        // ─── Cross-check: packages declared but no provider on deps ───
        if (crossCheck && (providerLanguagesInDeps.isNotEmpty() || dependsOnProviderCheck(toml))) {
            crossCheckProviders(toml, providerLanguagesInDeps, errors, lineIndex)
        }

        return Report(errors)
    }

    // ─── Per-language `packages` ────────────────────────────

    private fun validatePackages(
        lang: String,
        packages: List<String>,
        errors: MutableList<Error>,
        lineIndex: LineIndex?,
    ) {
        packages.forEachIndexed { i, pkg ->
            if (pkg.isBlank()) {
                errors += Error(
                    Location("[polyglot.$lang].packages[$i]", lineIndex?.locate("[polyglot.$lang]", "packages") ?: -1),
                    "package specifier must not be blank",
                )
            }
        }
    }

    // ─── `[polyglot.provider]` completeness + install template ─────

    /** A `{name}` token; a shell `${...}` is the shell's, not ours. */
    private val TOKEN = Regex("""(?<!\$)\{[A-Za-z_][A-Za-z0-9_.-]*\}""")
    private val LAUNCHER_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")
    private val OS_NAMES = setOf("linux", "macos", "windows")

    private fun validateProvider(
        p: ProviderSection,
        errors: MutableList<Error>,
        lineIndex: LineIndex?,
        requirePlaceholders: Boolean = true,
    ) {
        val section = "[polyglot.provider]"
        fun loc(key: String, sub: String = section) = Location("$sub.$key", lineIndex?.locate(sub, key) ?: -1)
        val required = mapOf(
            "language" to p.language,
            "install" to p.install,
            "runtime_env" to p.runtimeEnv,
            "runtime_dir" to p.runtimeDir,
        )
        for ((name, value) in required) {
            if (value.isNullOrBlank()) errors += Error(loc(name), "is required")
        }
        val t = p.table
        if (t.packages.isNotEmpty()) errors += Error(loc("packages"), "is not a provider key — packages are the user's, in [polyglot.<id>]")
        if (t.classpath.isNotEmpty()) errors += Error(loc("classpath"), "is not a provider key — host jars go in [polyglot.jvm] or [maven]")

        // Launchers: a name the install can use, and a main class.
        for ((name, l) in p.launchers) {
            val sub = "[polyglot.provider.launchers.$name]"
            if (!LAUNCHER_NAME.matches(name)) errors += Error(Location(sub, lineIndex?.locate(sub, "main") ?: -1),
                "launcher name must be letters, digits, '_', '-', '.' — got '$name'")
            if (l.main.isNullOrBlank()) errors += Error(loc("main", sub), "is required: the java main class the launcher runs")
            l.self?.let { self ->
                val bad = TOKEN.findAll(self).map { it.value }.filter { it != "{self}" }.toList()
                if (bad.isNotEmpty()) errors += Error(loc("self", sub), "unknown token${if (bad.size > 1) "s" else ""} ${bad.joinToString()} — only {self} (the launcher's own path)")
                if (!self.contains("{self}")) errors += Error(loc("self", sub), "must contain {self}, the launcher's own path")
            }
        }

        val install = p.install
        if (install != null && install.isNotBlank()) {
            val missing = buildList {
                if (!install.contains("{packages}")) add("{packages}")
                if (!install.contains("{dest}")) add("{dest}")
            }
            if (requirePlaceholders && missing.isNotEmpty()) {
                errors += Error(loc("install"),
                    "must contain " + missing.joinToString(" and ") + " placeholder" + (if (missing.size > 1) "s" else ""))
            }
            for (tok in TOKEN.findAll(install).map { it.value }.distinct()) {
                val known = tok in setOf("{packages}", "{dest}", "{prefix}") ||
                    (tok.startsWith("{launcher.") && tok.removePrefix("{launcher.").removeSuffix("}") in p.launchers)
                if (!known) errors += Error(loc("install"),
                    if (tok.startsWith("{launcher.")) "$tok names no [polyglot.provider.launchers.${tok.removePrefix("{launcher.").removeSuffix("}")}]"
                    else "unknown token $tok — known: {packages}, {dest}, {prefix}, {launcher.<name>}")
            }
        }

        // Options: `<id>.<Option>` keys of THIS provider's language, values with known tokens.
        val lang = p.language
        for ((tableName, opts) in listOf("options" to p.options, "options_if_installed" to p.optionsIfInstalled)) {
            val sub = "[polyglot.provider.$tableName]"
            for ((k, v) in opts) {
                if (lang != null && !k.startsWith("$lang.")) errors += Error(Location("$sub.\"$k\"", lineIndex?.locate(sub, "\"$k\"") ?: -1),
                    "option keys are '$lang.<Option>' — the options of the language this provider supplies")
                val bad = TOKEN.findAll(v).map { it.value }.filter { it !in OPTION_TOKENS }.toList()
                if (bad.isNotEmpty()) errors += Error(Location("$sub.\"$k\"", lineIndex?.locate(sub, "\"$k\"") ?: -1),
                    "unknown token ${bad.joinToString()} — known: ${OPTION_TOKENS.joinToString()}")
            }
        }
        p.eval?.let { e ->
            if (e.wrap.isNullOrBlank()) errors += Error(loc("wrap", "[polyglot.provider.eval]"), "is required when [polyglot.provider.eval] is declared")
            else if (!e.wrap.contains("{source}")) errors += Error(loc("wrap", "[polyglot.provider.eval]"), "must contain {source}, the expression")
        }
        for (os in p.keepContextOn) {
            if (os !in OS_NAMES) errors += Error(loc("keep_context_on"), "unknown OS '$os' — known: ${OS_NAMES.joinToString()}")
        }
    }

    /** The tokens a provider option value may hold (kept equal to the runtime's `PolyglotManifest.OPTION_TOKENS`). */
    val OPTION_TOKENS = setOf("{runtime_dir}", "{project}")

    // ─── `[jars]` URL#sha256:<hex64> ────────────────────────

    private val SHA256_HEX = Regex("[0-9a-fA-F]{64}")

    private fun validateJarSpec(
        name: String,
        spec: String,
        errors: MutableList<Error>,
        lineIndex: LineIndex?,
    ) {
        val loc = Location("[jars].$name", lineIndex?.locate("[jars]", "\"$name\"") ?: -1)
        val hash = spec.substringAfter("#sha256:", missingDelimiterValue = "")
        if (hash.isEmpty()) {
            errors += Error(loc, "URL must end with '#sha256:<64hex>' — got: $spec")
            return
        }
        if (!SHA256_HEX.matches(hash)) {
            errors += Error(loc, "sha256 must be 64 hex chars — got ${hash.length} chars")
        }
        val urlPart = spec.substringBefore("#sha256:")
        // `file:` covers both the two-slash absolute form (`file:///tmp/…`) and
        // the single-slash form JDK's `File.toURI()` emits (`file:/tmp/…`) —
        // both are valid, and either can appear in a manifest.
        if (!urlPart.startsWith("http://") && !urlPart.startsWith("https://") && !urlPart.startsWith("file:")) {
            errors += Error(loc, "URL scheme must be http/https/file — got: $urlPart")
        }
    }

    // ─── `[maven]` "group:artifact" = "version" ────────────────

    /** `group:artifact` — one colon, both halves non-empty. */
    private val MAVEN_KEY = Regex("[A-Za-z0-9_.\\-]+:[A-Za-z0-9_.\\-]+")

    /**
     * Validate one `[maven]` entry.
     *
     *   - Key must be `group:artifact` (one colon, both non-empty,
     *     only maven-legal characters).
     *   - Value must be a non-blank version. We stay lenient on the
     *     version shape — maven accepts semver, dates, `LATEST`,
     *     ranges — and let Aether surface a "bad version" at resolve
     *     time with a proper error path.
     */
    private fun validateMavenEntry(
        key: String,
        version: String,
        errors: MutableList<Error>,
        lineIndex: LineIndex?,
    ) {
        val loc = Location("[maven].\"$key\"", lineIndex?.locate("[maven]", "\"$key\"") ?: -1)
        if (!MAVEN_KEY.matches(key)) {
            errors += Error(
                loc,
                "maven key must be '<group>:<artifact>' — got '$key'",
            )
        }
        if (version.isBlank()) {
            errors += Error(loc, "maven version must not be blank")
        }
    }

    /**
     * Validate `[[maven-repo]]` entries. `url` must end with `/`
     * because Aether treats it as a base URI; missing trailing slash
     * silently breaks resolution for some repos. Reject blank ids so
     * the dedup key in the sync walker stays sane.
     */
    private fun validateMavenRepos(
        repos: List<MavenRepoConfig>,
        errors: MutableList<Error>,
        lineIndex: LineIndex?,
    ) {
        for ((i, r) in repos.withIndex()) {
            val loc = Location("[[maven-repo]][$i]", lineIndex?.locate("[[maven-repo]]", "id") ?: -1)
            if (r.id.isBlank()) errors += Error(loc, "id must not be blank")
            if (r.url.isBlank()) {
                errors += Error(loc, "url must not be blank")
            } else {
                if (!r.url.endsWith("/")) {
                    errors += Error(loc, "url must end with '/' — got '${r.url}'")
                }
                if (!r.url.startsWith("http://") && !r.url.startsWith("https://") && !r.url.startsWith("file:")) {
                    errors += Error(loc, "url scheme must be http/https/file — got '${r.url}'")
                }
            }
        }
        // Duplicate ids collapse silently at the resolver level — flag
        // it here so users see the shadowing up front.
        val seen = mutableSetOf<String>()
        for ((i, r) in repos.withIndex()) {
            if (!seen.add(r.id) && r.id.isNotBlank()) {
                errors += Error(
                    Location("[[maven-repo]][$i]", lineIndex?.locate("[[maven-repo]]", "id") ?: -1),
                    "duplicate id '${r.id}' — each maven-repo id must be unique",
                )
            }
        }
    }

    // ─── Cross-check: user declared packages but no provider on deps ─

    private fun dependsOnProviderCheck(toml: MezzeToml): Boolean =
        toml.polyglot.orEmpty().any { (k, t) -> k != "provider" && t.packages.isNotEmpty() }

    private fun crossCheckProviders(
        toml: MezzeToml,
        providerLanguagesInDeps: Set<String>,
        errors: MutableList<Error>,
        lineIndex: LineIndex?,
    ) {
        val declared = toml.polyglot.orEmpty().filterKeys { it != "provider" }.mapValues { it.value.packages }
        for ((lang, pkgs) in declared) {
            if (pkgs.isNotEmpty() && lang !in providerLanguagesInDeps) {
                errors += Error(
                    Location("[polyglot.$lang].packages", lineIndex?.locate("[polyglot.$lang]", "packages") ?: -1),
                    "declared but no provider found for language '$lang' — add the package that provides '$lang' to [dependencies]",
                )
            }
        }
    }

    // ─── "did you mean"? for unknown provider keys ─────────

    /**
     * Called by the CLI when it detects an unknown key inside
     * `[polyglot.provider]` (kotlinx-serialization with
     * `ignoreUnknownKeys = false` throws — we surface those upstream
     * and pass the unknown key here for a friendlier hint).
     */
    fun suggestProviderKey(unknown: String): String? {
        val known = com.mezze.language.cli.config.ManifestScan.PROVIDER_KEYS
        val lower = unknown.lowercase()
        val best = known.minByOrNull { levenshtein(lower, it) } ?: return null
        val dist = levenshtein(lower, best)
        // Suggest when the unknown is a plausible mistype of `best` — at
        // most 3 edits AWAY from `best`, or `best` is a prefix of the
        // input (e.g. `install_command` → `install`).
        return if (dist <= 3 || lower.startsWith(best) || best.startsWith(lower)) best else null
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1]
            else 1 + minOf(dp[i - 1][j], dp[i][j - 1], dp[i - 1][j - 1])
        }
        return dp[a.length][b.length]
    }

    // ─── Line-index helper (substring match — good enough) ─

    private class LineIndex(private val lines: List<String>) {
        /**
         * Best-effort line locator: finds the first line that begins with
         * `header` (e.g. "[polyglot.provider]"), then walks forward until it
         * hits a line whose trimmed form starts with `key = ` or `"key" = `.
         * Returns 1-based line number, or -1 when either the header or the
         * key isn't found.
         */
        fun locate(header: String, key: String): Int {
            var inHeader = false
            for ((i, raw) in lines.withIndex()) {
                val line = raw.trim()
                if (line == header) { inHeader = true; continue }
                if (line.startsWith("[") && line.endsWith("]")) {
                    inHeader = false
                    if (line == header) inHeader = true
                    continue
                }
                if (inHeader && (line.startsWith("$key ") || line.startsWith("$key=") ||
                        line.startsWith("\"$key\" ") || line.startsWith("\"$key\"="))) {
                    return i + 1
                }
            }
            return -1
        }
    }

    private fun buildLineIndex(text: String): LineIndex = LineIndex(text.lines())
}
