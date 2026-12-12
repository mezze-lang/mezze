package com.mezze.language.cli.`package`

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Data classes representing Mezze.toml manifest file structure
 *
 * Example Mezze.toml:
 * ```
 * [package]
 * name = "http_client"
 * version = "0.2.1"
 *
 * [lib]
 * path = "src/lib.mz"
 *
 * [[app]]
 * name = "http_client"
 * path = "src/app.mz"
 * entry = "main"
 *
 * [dependencies]
 * json = "https://github.com/mezze-lang/json/releases/download/v1.2.3/json.tar.gz#sha256:abc123..."
 *
 * [dev-dependencies]
 * test_framework = "https://github.com/mezze-lang/test/releases/download/v0.8.0/test.tar.gz#sha256:def456..."
 * ```
 */
@Serializable
data class MezzeToml(
    val `package`: PackageMetadata,
    val lib: LibraryConfig? = null,
    val app: List<AppConfig>? = null,
    /** `[paths]` — where the project store, build output, dependency cache and mez home live. See config.ConfigResolver. */
    val paths: PathsConfig? = null,
    /** `[tool]` — options for the `mez` tool itself (its heap), not for apps. See config.ToolOptions. */
    val tool: ToolConfig? = null,
    val dependencies: Map<String, String> = emptyMap(),
    @SerialName("dev-dependencies")
    val devDependencies: Map<String, String> = emptyMap(),
    /** Per-project toolchain pin — which `mez` version builds/runs this project. */
    val toolchain: ToolchainConfig? = null,
    /**
     * Local path dependencies — `name = "../relative/or/abs/path"` pointing at
     * another Mezze package on disk. `mez sync` symlinks each into
     * `.deps/mezze/<name>-<version>/`, where the module resolver already looks,
     * so `use <name>::...` resolves against live source (edits reflect
     * immediately). Registry deps (URL#sha256) stay in `[dependencies]`.
     */
    @SerialName("path-dependencies")
    val pathDependencies: Map<String, String> = emptyMap(),
    /**
     * Optional polyglot configuration. Runtime code (`EmbeddedExec`,
     * `RuntimeServer`) reads these sections independently via
     * `PolyglotManifest` — the field lives here purely so `mez check`
     * and friends can validate schema shape. Absence == no polyglot.
     *
     * User project schema — one field per language, `packages`, whose
     * entries are language-native specifiers interpreted by that
     * language's provider package (mezze-python / mezze-js / …):
     *
     *     [polyglot.python]
     *     packages = ["numpy>=1.24.0", "requests"]
     *
     *     [polyglot.js]
     *     packages = ["lodash@4.17.21"]
     *
     *     [polyglot.wasm]
     *     packages = ["https://.../foo.wasm#sha256:..."]
     *
     *     [polyglot.jvm]
     *     packages = ["https://repo1.maven.org/.../commons-lang3-3.14.0.jar#sha256:..."]
     *
     * Provider packages (mezze-python etc.) declare `[polyglot.provider]`
     * with the install command template + runtime env; user projects
     * never write this section.
     *
     * Legacy fields (`python_path`, `classpath`, `node_modules`, `modules`)
     * stay parseable so pre-migration projects and bundled examples keep
     * running while the provider ecosystem grows.
     */
    val polyglot: PolyglotSection? = null,
    /**
     * Package config CONTRIBUTIONS — `[[contributes]]` entries a package ships
     * so that installing it scaffolds default config into the CONSUMER's
     * Mezze.toml (e.g. mezze-python contributes `[polyglot.python]`; a linter
     * contributes `[lint.<name>]`; an LSP extension contributes `[lsp.<name>]`).
     * mez does the write (a package never edits your file directly), MERGES key-
     * by-key (your existing values always win), and only into namespaced
     * sections the package owns. See ConfigContributions.
     */
    val contributes: List<ContributesEntry> = emptyList(),
    /**
     * Universal `[jars]` table — a map of `name = "url#sha256:hex64"`.
     * Works both in user projects (as extra JVM classpath entries) and
     * in provider packages (declaring the graal-language jars to fetch).
     * `mez sync` verifies each sha256 against `<deps>/store/jars/<sha>/`.
     */
    val jars: Map<String, String> = emptyMap(),
    /**
     * Universal `[maven]` table — a map of `"group:artifact" = "version"`.
     * Resolved through Apache Aether into `<deps>/maven/`, with
     * proper transitive-dep handling + Maven Central as the default
     * remote. Any `[[maven-repo]]` entries below add extra remotes.
     *
     *     [maven]
     *     "org.graalvm.python:python-language" = "25.0.3"
     *
     * The key is deliberately `group:artifact` (not the whole coord)
     * so pinning a version doesn't require rewriting the key. `mez sync`
     * assembles the actual coord internally as `<key>:<value>`.
     *
     * Same as `[jars]`: works in user projects (extra classpath) AND in
     * provider packages (declaring language jars). New-schema-additive
     * with `[jars]` — a manifest may declare both during migration.
     */
    val maven: Map<String, String> = emptyMap(),
    /**
     * Additional maven remotes for `[maven]` resolution beyond Maven
     * Central. Array-of-tables so multiple can be declared:
     *
     *     [[maven-repo]]
     *     id  = "mezze-lang"
     *     url = "https://raw.githubusercontent.com/mezze-lang/mezze-maven/main/"
     *
     * `url` MUST end with `/` (Aether treats it as a base URI); `id`
     * must be unique per manifest — the sync walker merges across the
     * graph and dedupes on `id`.
     */
    @SerialName("maven-repo")
    val mavenRepos: List<MavenRepoConfig> = emptyList(),
) {
    /**
     * `[maven]` keys are always quoted in TOML (they contain `:`, a
     * non-bare-key character). ktoml keeps the quotes as part of the
     * key string, so we strip them once at the model boundary — every
     * consumer sees `group:artifact` in its unquoted form.
     */
    val mavenNormalized: Map<String, String>
        get() = maven.mapKeys { (k, _) -> stripTomlQuotes(k) }
}

private fun stripTomlQuotes(s: String): String =
    if (s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
        s.substring(1, s.length - 1)
    } else {
        s
    }

/**
 * One `[[maven-repo]]` entry — an extra remote maven repo the resolver
 * consults after Central. See [MezzeToml.mavenRepos].
 */
@Serializable
data class MavenRepoConfig(
    val id: String,
    val url: String,
)

/**
 * `[toolchain]` — pins the Mezze toolchain a project uses.
 *
 *     [toolchain]
 *     channel = "0.1"      # a track ("0.1", "nightly") or an exact pin ("0.1.3")
 *
 * `mez` resolves this against the toolchains installed in `~/.mezze/toolchains/`
 * (see ToolchainResolver). Overridden by `mez +<ver>` or `MEZ_VERSION`.
 */
@Serializable
data class ToolchainConfig(
    val channel: String? = null,
)

/**
 * Manifest-level polyglot block. Each language sub-section is optional.
 * `provider` is only meaningful in a provider package (mezze-python,
 * mezze-js, …); user projects leave it null.
 */
@Serializable
data class PolyglotSection(
    val python: PythonSection? = null,
    val jvm: JvmSection? = null,
    val js: JsSection? = null,
    val wasm: WasmSection? = null,
    val provider: ProviderSection? = null,
)

/**
 * `[polyglot.python]`. Presence of the section itself opts the run in
 * to the `python` Truffle language — no boolean flag needed.
 *
 * `packages` is the new user-facing field: a list of pip specifiers
 * (`"numpy>=1.24.0"`, `"requests==2.31.0"`, …) that the provider
 * package's install template turns into a real install at sync time.
 *
 * `python_path` is legacy — pre-provider projects that ship their own
 * venv still use it. Resolved relative to this manifest's directory;
 * absolute paths pass through.
 */
@Serializable
data class PythonSection(
    /** Pip-style package specifiers; the mezze-python provider installs them. */
    val packages: List<String> = emptyList(),
    @SerialName("python_path")
    val pythonPath: String? = null,
    val options: Map<String, String> = emptyMap(),
)

/**
 * `[polyglot.jvm]`. `packages` are `url#sha256:hex64` JAR URLs (the new
 * scheme); `classpath` is the legacy list of local jar paths. Both
 * appear on the wire-child JVM's `-cp` so `java::type("com.foo.Bar")`
 * resolves. Legacy paths follow the same resolution rules as
 * [PythonSection.pythonPath].
 */
@Serializable
data class JvmSection(
    /** URL#sha256 jar entries fetched into `<deps>/store/jars/<sha>/`. */
    val packages: List<String> = emptyList(),
    val classpath: List<String> = emptyList(),
)

/**
 * `[polyglot.js]`. Presence enables the `js` Truffle language.
 * `packages` are npm-style specifiers (`"lodash@4.17.21"`), interpreted
 * by the mezze-js provider. `node_modules` is legacy — pre-provider
 * projects that ship their own `node_modules/` still use it.
 */
@Serializable
data class JsSection(
    /** npm-style specifiers; the mezze-js provider installs them. */
    val packages: List<String> = emptyList(),
    @SerialName("node_modules")
    val nodeModules: String? = null,
    val options: Map<String, String> = emptyMap(),
)

/**
 * `[polyglot.wasm]`. Presence enables the `wasm` Truffle language.
 * `packages` are `url#sha256:hex64` entries pointing at `.wasm` modules;
 * `modules` is legacy — pre-provider projects that hand-list local
 * modules still use it.
 */
@Serializable
data class WasmSection(
    /** URL#sha256 .wasm module entries. */
    val packages: List<String> = emptyList(),
    val modules: List<String> = emptyList(),
    val options: Map<String, String> = emptyMap(),
)

/**
 * `[polyglot.provider]` — declared ONLY in a provider package's
 * `Mezze.toml`. Tells `mez sync` how to install the user's declared
 * `packages` and tells the runtime how to expose the install location
 * to the underlying Graal language. User projects never write this.
 *
 *     [polyglot.provider]
 *     language     = "python"                                                     # graalvm language id
 *     install      = "{prefix}/bin/graalpy -m pip install --target {dest} {packages}"
 *     runtime_env  = "PYTHONPATH"
 *     runtime_dir  = ".deps/python"
 *
 * `install` MUST contain both `{packages}` and `{dest}` placeholders;
 * `{prefix}` is optional (expands to the provider's install prefix).
 */
@Serializable
data class ProviderSection(
    /** GraalVM language id (`"python"`, `"js"`, `"wasm"`, `"java"`). */
    val language: String? = null,
    /** Shell install command template with `{packages}` + `{dest}` placeholders. */
    val install: String? = null,
    /** Env-var name the runtime sets to the resolved install dir. */
    @SerialName("runtime_env")
    val runtimeEnv: String? = null,
    /** Relative dir where installed packages land (under project root). */
    @SerialName("runtime_dir")
    val runtimeDir: String? = null,
    /**
     * Minimum `mez` toolchain version this provider's generated code needs,
     * as `MAJOR.MINOR.PATCH` (e.g. the first release shipping `lift` / the
     * bulk scalar-seq verbs / the ScalarSequence codec hooks). `mez sync`
     * refuses to proceed when the running toolchain is an OLDER release, so a
     * consumer on a stale `mez` fails loudly here instead of hitting confusing
     * "no variant tag matched" / "Field 'encode_int_seq' not found" errors at
     * run time. Omitted, or a dev (`nightly-*`) toolchain, skips the check.
     */
    @SerialName("min_toolchain")
    val minToolchain: String? = null,
)

/**
 * One `[[contributes]]` entry — default config a package scaffolds into a
 * consumer's Mezze.toml on install. [section] is the dotted TOML path to merge
 * into (e.g. `polyglot.python`, `lint.foo`); [values] are the key/values to
 * write there; [subsections] are nested tables (e.g. `options`) rendered as
 * `[<section>.<sub>]`. mez merges these key-by-key — an existing key in the
 * consumer's file is never overwritten. See ConfigContributions.
 */
@Serializable
data class ContributesEntry(
    val section: String? = null,
    val values: Map<String, String> = emptyMap(),
    val subsections: Map<String, Map<String, String>> = emptyMap(),
)

/**
 * `[paths]` — every key optional; each overrides one built-in location:
 *
 *     [paths]
 *     store = ".mez"           # project store
 *     out   = ".build"         # jars / launchers / native binaries
 *     deps  = "~/.mezze/cache" # shared dependency cache
 *     home  = "~/.mezze"       # toolchains + shells
 *
 * Read (with line numbers, and validated) by `config.ManifestScan` /
 * `config.ConfigResolver`; the field exists here so the manifest decode accepts
 * the section. Precedence: flag > env > Mezze.toml > default.
 */
@Serializable
data class PathsConfig(
    val store: String? = null,
    val out: String? = null,
    val deps: String? = null,
    val home: String? = null,
)

@Serializable
data class ToolConfig(
    val options: List<String> = emptyList(),
)

@Serializable
data class PackageMetadata(
    val name: String,
    val version: String
)

@Serializable
data class LibraryConfig(
    val path: String = "src/lib.mz"
)

/**
 * One `[[app]]`. `name`, `path` and `entry` are REQUIRED — there is no default
 * for any of them; a missing one is a configuration error naming the key and its
 * line (config.ConfigResolver), never a silent fallback. The rest are optional
 * overrides:
 *
 *     [[app]]
 *     name   = "server"
 *     path   = "src/server.mz"
 *     entry  = "main"
 *     jvm    = ["-XX:+UseZGC", "-Xmx2g"]
 *     native = { build = "full", options = ["-march=native"] }
 *     engine = { "engine.Mode" = "latency" }
 *
 * Commands read the merged, validated values from config.ActiveConfig — this
 * data class is the decode shape only.
 */
@Serializable
data class AppConfig(
    val name: String,
    val path: String,
    /** Entry point function name. */
    val entry: String,
    val jvm: List<String> = emptyList(),
    val native: NativeConfig? = null,
    /** Truffle engine options; ktoml keeps the quotes of a quoted key — read them via config.ManifestScan. */
    val engine: Map<String, String> = emptyMap(),
)

/** `native = { build = "quick"|"full", options = [...] }` inside an `[[app]]`. */
@Serializable
data class NativeConfig(
    val build: String? = null,
    val options: List<String> = emptyList(),
)

/**
 * Parse a `github:<owner>/<repo>@<ref>` short form (used in `[dependencies]`)
 * into its three components.
 *
 * Example: `"github:mezze-lang/mezze-python@1.0.0"` → `Triple("mezze-lang", "mezze-python", "1.0.0")`.
 *
 * The `<ref>` may be a tag, branch, or commit sha — anything `git clone --branch`
 * accepts. Missing `@ref` and malformed `owner/repo` are hard errors: they
 * cannot pass through as unresolvable specs because that would silently break
 * reproducibility.
 */
fun parseGithubDep(spec: String): Triple<String, String, String> {
    if (!spec.startsWith("github:")) {
        throw IllegalArgumentException(
            "Not a github dependency spec: $spec\n\n" +
                "💡 GitHub deps look like: github:<owner>/<repo>@<ref>\n" +
                "   Example: mezze-python = \"github:mezze-lang/mezze-python@1.0.0\""
        )
    }
    val body = spec.removePrefix("github:")
    val atIdx = body.lastIndexOf('@')
    if (atIdx <= 0 || atIdx == body.length - 1) {
        throw IllegalArgumentException(
            "Invalid github dependency spec: $spec\n" +
                "   Missing '@<ref>' — a tag, branch, or commit sha is required for reproducibility.\n\n" +
                "💡 Format: github:<owner>/<repo>@<ref>\n" +
                "   Example: mezze-python = \"github:mezze-lang/mezze-python@1.0.0\""
        )
    }
    val ownerRepo = body.substring(0, atIdx)
    val ref = body.substring(atIdx + 1)
    val slash = ownerRepo.indexOf('/')
    if (slash <= 0 || slash == ownerRepo.length - 1 || ownerRepo.indexOf('/', slash + 1) != -1) {
        throw IllegalArgumentException(
            "Invalid github dependency spec: $spec\n" +
                "   Expected exactly one '/' between owner and repo, got '$ownerRepo'.\n\n" +
                "💡 Format: github:<owner>/<repo>@<ref>"
        )
    }
    val owner = ownerRepo.substring(0, slash)
    val repo = ownerRepo.substring(slash + 1)
    // Guard against shell/URL metacharacters — the components flow into a
    // ProcessBuilder-invoked `git clone` URL, so refuse anything exotic.
    val safe = Regex("[A-Za-z0-9._\\-]+")
    if (!owner.matches(safe) || !repo.matches(safe)) {
        throw IllegalArgumentException(
            "Invalid github owner/repo in $spec — only letters, digits, '.', '_', '-' are allowed."
        )
    }
    if (ref.isBlank() || ref.any { it.isWhitespace() } ||
        ref.contains("..") || ref.startsWith("-") ||
        ref.any { c -> c in "\"'`$();|&<>\\" }) {
        throw IllegalArgumentException(
            "Invalid github ref '$ref' in $spec — refuse whitespace, shell metacharacters, or '..'."
        )
    }
    return Triple(owner, repo, ref)
}

/**
 * Parse dependency URL with checksum
 *
 * Example: "https://github.com/user/pkg/releases/download/v1.0.0/pkg.tar.gz#sha256:abc123..."
 *
 * Returns: Pair(url, checksum)
 */
fun parseDependencyUrl(fullUrl: String): Pair<String, String> {
    val parts = fullUrl.split("#sha256:")

    if (parts.size != 2) {
        throw IllegalArgumentException(
            "Invalid dependency URL format. Expected: <url>#sha256:<checksum>\n" +
            "Got: $fullUrl\n\n" +
            "💡 Dependency URLs must include a SHA-256 checksum for security.\n" +
            "   Example: https://github.com/user/pkg/releases/download/v1.0.0/pkg.tar.gz#sha256:abc123..."
        )
    }

    val url = parts[0]
    val checksum = parts[1]

    if (checksum.length != 64) {
        throw IllegalArgumentException(
            "Invalid SHA-256 checksum length. Expected 64 hex characters, got ${checksum.length}.\n" +
            "Checksum: $checksum\n\n" +
            "💡 SHA-256 checksums must be exactly 64 hexadecimal characters."
        )
    }

    if (!checksum.matches(Regex("[0-9a-fA-F]{64}"))) {
        throw IllegalArgumentException(
            "Invalid SHA-256 checksum format. Must contain only hexadecimal characters (0-9, a-f).\n" +
            "Checksum: $checksum"
        )
    }

    return Pair(url, checksum)
}

/**
 * Extract package name from dependency URL
 *
 * Example: "https://github.com/user/json/releases/download/v1.2.3/json.tar.gz#sha256:abc..."
 * Returns: "json"
 */
fun extractPackageNameFromUrl(fullUrl: String): String {
    val url = fullUrl.split("#")[0]
    val filename = url.substringAfterLast("/")

    // Remove .tar.gz extension
    val packageName = when {
        filename.endsWith(".tar.gz") -> filename.removeSuffix(".tar.gz")
        filename.endsWith(".tgz") -> filename.removeSuffix(".tgz")
        else -> throw IllegalArgumentException(
            "Invalid package archive format. Expected .tar.gz or .tgz file.\n" +
            "Got: $filename\n\n" +
            "💡 Mezze packages must be distributed as .tar.gz archives."
        )
    }

    // Extract version from package name (e.g., "json-1.2.3" -> "json")
    val nameWithoutVersion = packageName.replace(Regex("-\\d+\\.\\d+\\.\\d+.*$"), "")

    if (!nameWithoutVersion.matches(Regex("[a-z][a-z0-9_-]*"))) {
        throw IllegalArgumentException(
            "Invalid package name: $nameWithoutVersion\n\n" +
            "💡 Package names must:\n" +
            "   - Start with a lowercase letter\n" +
            "   - Contain only lowercase letters, numbers, underscores, and hyphens\n" +
            "   - Hyphens are treated as underscores in imports (mezze-python → use mezze_python)"
        )
    }

    return nameWithoutVersion
}

/**
 * Validate package name format
 */
/**
 * The MODULE spelling of a package name — how it appears in `use` and as its
 * `.deps/mezze/<dir>` directory. Cargo's model: a declared package name may
 * contain hyphens (natural for a GitHub repo like `mezze-python`), but a module
 * path segment can't (`mezze-python` would parse as `mezze` minus `python`), so
 * the import spelling replaces `-` with `_` (`mezze_python`). Normalizing HERE,
 * at every boundary where a declared name becomes a dir or is matched against an
 * import, is what lets `use mezze_python::…` resolve a dep declared
 * `mezze-python`. Idempotent — a name already in module form is unchanged.
 */
fun packageNameToModule(name: String): String = name.replace('-', '_')

fun validatePackageName(name: String) {
    // The DECLARED name may use hyphens (Cargo-style, matching a repo name); the
    // module/import spelling is its `-`→`_` normalization (packageNameToModule).
    // We validate the declared form here and reject anything the normalization
    // still couldn't turn into a legal module segment.
    if (!name.matches(Regex("[a-z][a-z0-9_-]*"))) {
        throw IllegalArgumentException(
            "Invalid package name: $name\n\n" +
            "💡 Package names must:\n" +
            "   - Start with a lowercase letter\n" +
            "   - Contain only lowercase letters, numbers, underscores, and hyphens\n" +
            "   - Hyphens are treated as underscores in imports (mezze-python → use mezze_python)\n\n" +
            "Examples:\n" +
            "   ✅ json_parser\n" +
            "   ✅ http_client\n" +
            "   ✅ mezze-python   (imported as mezze_python)\n" +
            "   ❌ JsonParser (no camelCase)\n" +
            "   ❌ 2fast (cannot start with number)"
        )
    }
}

/**
 * Validate semantic version format
 */
fun validateVersion(version: String) {
    if (!version.matches(Regex("\\d+\\.\\d+\\.\\d+(-.+)?"))) {
        throw IllegalArgumentException(
            "Invalid version format: $version\n\n" +
            "💡 Versions must follow semantic versioning (semver):\n" +
            "   Format: MAJOR.MINOR.PATCH[-PRERELEASE]\n\n" +
            "Examples:\n" +
            "   ✅ 1.0.0\n" +
            "   ✅ 0.2.1\n" +
            "   ✅ 1.0.0-alpha\n" +
            "   ✅ 2.1.3-beta.1\n" +
            "   ❌ 1.0 (missing patch version)\n" +
            "   ❌ v1.0.0 (no 'v' prefix)\n" +
            "   ❌ 1.0.0.0 (too many version parts)\n\n" +
            "Learn more: https://semver.org"
        )
    }
}
