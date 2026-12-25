package com.mezze.language.cli.config

import java.io.File

/**
 * Merges the four configuration layers — built-in default < Mezze.toml < env <
 * flag — and validates every source ONCE, before any command does work.
 *
 * [resolve] never throws for a bad value: it collects every problem and returns
 * them all, so one run reports everything wrong at once. [resolveOrThrow] turns
 * a non-empty problem list into a [ConfigError].
 */
object ConfigResolver {

    // Environment variable names.
    const val ENV_JAVA_OPTS = "MEZZE_JAVA_OPTS"
    const val ENV_NATIVE_OPTS = "MEZZE_NATIVE_OPTS"
    const val ENV_NATIVE_BUILD = "MEZZE_NATIVE_BUILD"
    const val ENV_ENGINE_OPTS = "MEZZE_ENGINE_OPTS"
    const val ENV_STORE_DIR = "MEZZE_STORE_DIR"
    const val ENV_OUT_DIR = "MEZZE_OUT_DIR"
    const val ENV_DEPS_DIR = "MEZZE_DEPS_DIR"
    const val ENV_HOME = "MEZZE_HOME"

    /** Variables that were renamed; setting one is an error naming the new one. */
    private val RENAMED_ENV = mapOf("MEZZE_CACHE_DIR" to ENV_STORE_DIR)

    /** Default directory names, relative to the project root / home. */
    const val DEFAULT_STORE = ".mez"
    const val DEFAULT_OUT = ".build"

    private val IDENT = Regex("[a-z_][A-Za-z0-9_]*")
    /** `group.Name` — Truffle option names are dotted (`engine.Mode`, `compiler.InliningRecursionDepth`). */
    private val ENGINE_KEY = Regex("[A-Za-z][A-Za-z0-9]*(\\.[A-Za-z0-9_-]+)+")

    data class Inputs(
        /** The directory holding Mezze.toml, or null outside a project. */
        val projectRoot: File?,
        /** Mezze.toml's text when [projectRoot] is set. */
        val manifestText: String?,
        val env: Map<String, String>,
        val flags: ConfigFlags,
        /** What relative flag / env paths resolve against. */
        val cwd: File,
        val userHome: File,
    )

    data class Resolution(val config: EffectiveConfig, val problems: List<ConfigProblem>)

    fun resolveOrThrow(inputs: Inputs): EffectiveConfig {
        val r = resolve(inputs)
        if (r.problems.isNotEmpty()) throw ConfigError(r.problems)
        return r.config
    }

    fun resolve(inputs: Inputs): Resolution {
        val problems = mutableListOf<ConfigProblem>()
        problems += inputs.flags.problems
        val scan = inputs.manifestText?.let { ManifestScan.scan(it) }
        if (scan != null) problems += scan.problems

        // ── env: renamed + blank ──
        for ((old, new) in RENAMED_ENV) if (inputs.env.containsKey(old)) {
            problems += ConfigProblem(old, Source.Env(old), quote(inputs.env.getValue(old)),
                "`$old` was renamed", "set `$new` instead (and unset `$old`)")
        }
        val env = LinkedHashMap<String, Sourced<String>>()
        for (name in listOf(ENV_JAVA_OPTS, ENV_NATIVE_OPTS, ENV_NATIVE_BUILD, ENV_ENGINE_OPTS, ENV_STORE_DIR, ENV_OUT_DIR, ENV_DEPS_DIR, ENV_HOME)) {
            val v = inputs.env[name] ?: continue
            if (v.isBlank()) {
                problems += ConfigProblem(name, Source.Env(name), quote(v),
                    if (v.isEmpty()) "is set but empty" else "is set but only whitespace",
                    "unset it (`unset $name`, or `env -u $name mez …`) or give it a value")
                continue
            }
            env[name] = Sourced(v, Source.Env(name))
        }

        // ── paths ──
        val root = inputs.projectRoot
        val tomlPaths = scan?.paths.orEmpty()
        fun tomlPath(key: String): Sourced<String>? {
            val raw = tomlPaths[key] ?: return null
            if (raw !is ManifestScan.Raw.Str) {
                problems += ConfigProblem("paths.$key", Source.Toml(raw.line), describe(raw),
                    "must be a string", "$key = \"<dir>\"")
                return null
            }
            return Sourced(raw.value, Source.Toml(raw.line))
        }
        val flags = inputs.flags

        fun pick(key: String, flag: Sourced<String>?, envName: String, default: () -> File): Sourced<File> {
            val toml = tomlPath(key)
            // Every layer is validated, not just the winner: a broken lower layer
            // would surface the day the higher one is removed.
            val clean = listOfNotNull(flag, env[envName], toml).associateWith { checkString("paths.$key", it, problems, fixKey = key) }
            val chosen = flag ?: env[envName] ?: toml ?: return Sourced(default(), Source.Default)
            val base = if (chosen.source is Source.Toml && root != null) root else inputs.cwd
            val file = expand(chosen.value.trim().ifEmpty { "." }, base, inputs.userHome)
            if (clean[chosen] == true) checkWritable("paths.$key", chosen, file, problems)
            return Sourced(file, chosen.source)
        }
        val home = pick("home", flags.mezzeHome, ENV_HOME) { File(inputs.userHome, ".mezze") }
        val paths = EffectivePaths(
            store = pick("store", flags.storeDir, ENV_STORE_DIR) { File(root ?: inputs.cwd, DEFAULT_STORE) },
            out = pick("out", flags.outDir, ENV_OUT_DIR) { File(root ?: inputs.cwd, DEFAULT_OUT) },
            deps = pick("deps", flags.depsDir, ENV_DEPS_DIR) { File(home.value, "cache") },
            home = home,
        )

        // ── shared per-app layers from env + flags ──
        val envJvm = env[ENV_JAVA_OPTS]?.let { splitOpts(it) }.orEmpty()
        val envNative = env[ENV_NATIVE_OPTS]?.let { splitOpts(it) }.orEmpty()
        val envEngine = env[ENV_ENGINE_OPTS]?.let { parseEngineEnv(it, problems) }.orEmpty()
        flags.jvmOpts.forEach { checkOption("jvm", it, problems, scope = null) }
        flags.nativeOpts.forEach { checkOption("native.options", it, problems, scope = null) }
        val flagEngine = flags.engineOpts.mapNotNull { parsePair(it, "engine", problems, scope = null) }
        val sharedBuild = flags.nativeBuild?.let { nativeBuild(it, "--native", problems, scope = null) }
            ?: env[ENV_NATIVE_BUILD]?.let { nativeBuild(it, ENV_NATIVE_BUILD, problems, scope = null) }

        // ── the tool's own options ──
        val toolOptions = ToolOptions.resolve(
            scan?.tool?.get("options"),
            inputs.env[ToolOptions.ENV]?.let { v ->
                if (v.isBlank()) {
                    problems += ConfigProblem(ToolOptions.ENV, Source.Env(ToolOptions.ENV), quote(v),
                        if (v.isEmpty()) "is set but empty" else "is set but only whitespace",
                        "unset it (`unset ${ToolOptions.ENV}`, or `env -u ${ToolOptions.ENV} mez …`) or give it a value")
                    null
                } else Sourced(v, Source.Env(ToolOptions.ENV))
            },
            flags.toolOpts, problems,
        )

        // ── apps ──
        val apps = mutableListOf<EffectiveApp>()
        // An app name's [AppName.key] to the name as written and its line: the first app to use it.
        val seen = HashMap<String, Pair<String, Int>>()
        for (block in scan?.apps.orEmpty()) {
            apps += resolveApp(block, root, inputs, seen, problems,
                envJvm, envNative, envEngine, flagEngine, sharedBuild) ?: continue
        }

        // ── --app ──
        val requested = flags.app
        if (requested != null) {
            if (checkString("--app", requested, problems, fixKey = null) && root != null && scan != null && scan.problems.isEmpty()) {
                if (apps.none { it.name.value == requested.value }) {
                    val names = apps.map { it.name.value }
                    val near = Suggest.closest(requested.value, names)
                    problems += ConfigProblem("--app", requested.source, quote(requested.value),
                        if (names.isEmpty()) "Mezze.toml has no [[app]]" else "no [[app]] is named ${quote(requested.value)}",
                        when {
                            near != null -> "did you mean `--app $near`?"
                            names.isNotEmpty() -> "apps: ${names.joinToString(", ")}"
                            else -> "add an [[app]] with name, path and entry"
                        })
                }
            }
        }

        val config = EffectiveConfig(
            root, paths, apps, requested,
            sharedJvm = envJvm.map { Sourced(it, Source.Env(ENV_JAVA_OPTS)) } + flags.jvmOpts,
            sharedEngine = envEngine.map { (k, v) -> k to Sourced(v, Source.Env(ENV_ENGINE_OPTS)) } + flagEngine,
            toolOptions = toolOptions,
        )
        // Report in reading order: Mezze.toml top to bottom, then env, then flags.
        val ordered = problems.distinct().sortedWith(compareBy({
            when (it.source) { is Source.Toml -> 0; is Source.Env -> 1; is Source.Flag -> 2; Source.Default -> 3 }
        }, { (it.source as? Source.Toml)?.line ?: 0 }))
        return Resolution(config, ordered)
    }

    private fun resolveApp(
        block: ManifestScan.AppBlock,
        root: File?,
        inputs: Inputs,
        seen: HashMap<String, Pair<String, Int>>,
        problems: MutableList<ConfigProblem>,
        envJvm: List<String>,
        envNative: List<String>,
        envEngine: List<Pair<String, String>>,
        flagEngine: List<Pair<String, Sourced<String>>>,
        /** `--native=<build>`, else MEZZE_NATIVE_BUILD, already checked. */
        sharedBuild: Sourced<NativeBuild>?,
    ): EffectiveApp? {
        val k = block.keys
        val rawName = k["name"]
        val nameScope = (rawName as? ManifestScan.Raw.Str)?.value?.let { "[[app]] ${quote(it)}" } ?: "[[app]] at line ${block.line}"

        fun required(key: String, example: String): Sourced<String>? {
            val raw = k[key]
            if (raw == null) {
                problems += ConfigProblem(key, Source.Toml(block.line), null,
                    "is required in every [[app]] (there is no default)", "add `$key = $example`", nameScope)
                return null
            }
            if (raw !is ManifestScan.Raw.Str) {
                problems += ConfigProblem(key, Source.Toml(raw.line), describe(raw), "must be a string",
                    "$key = $example", nameScope)
                return null
            }
            val s = Sourced(raw.value, Source.Toml(raw.line))
            return if (checkString(key, s, problems, fixKey = key, scope = nameScope)) s else null
        }

        val name = required("name", "\"server\"")
        if (name != null) {
            AppName.problem(name.value)?.let { why ->
                problems += ConfigProblem("name", name.source, quote(name.value),
                    "$why (an app name is lowercase letters and digits, single `-` or `_` between them, " +
                        "starting with a letter)",
                    "name = \"${AppName.suggest(name.value)}\"", nameScope)
            }
            val first = seen[AppName.key(name.value)]
            if (first != null) {
                val (firstName, firstLine) = first
                problems += ConfigProblem("name", name.source, quote(name.value),
                    if (firstName == name.value) "is used by two apps (the first is at Mezze.toml:$firstLine)"
                    else "is the same name as ${quote(firstName)} at Mezze.toml:$firstLine (`-` and `_` count as one)",
                    "give each [[app]] its own name", nameScope)
            } else {
                seen[AppName.key(name.value)] = name.value to (name.source as Source.Toml).line
            }
        }

        val path = required("path", "\"src/app.mz\"")
        if (path != null && root != null) checkAppPath(path, root, problems, nameScope)

        val entry = required("entry", "\"main\"")
        if (entry != null && !IDENT.matches(entry.value)) {
            problems += ConfigProblem("entry", entry.source, quote(entry.value),
                "is not a function name (a lowercase letter or `_`, then letters, digits or `_`)",
                "entry = \"main\"", nameScope)
        }

        // jvm
        val tomlJvm = mutableListOf<Sourced<String>>()
        k["jvm"]?.let { raw ->
            if (raw is ManifestScan.Raw.StrList) {
                for (o in raw.values) {
                    val s = Sourced(o, Source.Toml(raw.line))
                    checkOption("jvm", s, problems, nameScope)
                    tomlJvm += s
                }
            } else {
                problems += ConfigProblem("jvm", Source.Toml(raw.line), describe(raw),
                    "must be an array of strings, one option each", "jvm = [\"-Xmx2g\"]", nameScope)
            }
        }

        // native
        var tomlBuild: Sourced<NativeBuild>? = null
        val tomlNative = mutableListOf<Sourced<String>>()
        k["native"]?.let { raw ->
            if (raw !is ManifestScan.Raw.Table) {
                problems += ConfigProblem("native", Source.Toml(raw.line), describe(raw),
                    "must be a table", "native = { build = \"full\" }", nameScope)
                return@let
            }
            // Unknown keys (the removed `level` among them) are ManifestScan's to report.
            raw.entries["build"]?.let { b ->
                if (b is ManifestScan.Raw.Str) tomlBuild = nativeBuild(Sourced(b.value, Source.Toml(b.line)), "native.build", problems, nameScope)
                else problems += ConfigProblem("native.build", Source.Toml(b.line), describe(b),
                    "must be \"quick\" or \"full\"", "native = { build = \"full\" }", nameScope)
            }
            raw.entries["options"]?.let { op ->
                if (op is ManifestScan.Raw.StrList) {
                    for (o in op.values) {
                        val s = Sourced(o, Source.Toml(op.line))
                        checkOption("native.options", s, problems, nameScope)
                        tomlNative += s
                    }
                } else {
                    problems += ConfigProblem("native.options", Source.Toml(op.line), describe(op),
                        "must be an array of strings, one native-image option each",
                        "native = { build = \"full\", options = [\"-march=native\"] }", nameScope)
                }
            }
        }

        // engine
        val engine = mutableListOf<Pair<String, Sourced<String>>>()
        k["engine"]?.let { raw ->
            if (raw !is ManifestScan.Raw.Table) {
                problems += ConfigProblem("engine", Source.Toml(raw.line), describe(raw),
                    "must be a table of option = \"value\"", "engine = { \"engine.Mode\" = \"latency\" }", nameScope)
                return@let
            }
            for ((ek, ev) in raw.entries) {
                if (ev !is ManifestScan.Raw.Str) {
                    problems += ConfigProblem("engine", Source.Toml(ev.line), "\"$ek\" = ${describe(ev)}",
                        "values are strings", "\"$ek\" = \"${(ev as? ManifestScan.Raw.Other)?.rendered ?: "…"}\"", nameScope)
                    continue
                }
                val pair = parsePair(Sourced("$ek=${ev.value}", Source.Toml(ev.line)), "engine", problems, nameScope, tomlKey = ek, tomlValue = ev.value)
                    ?: continue
                engine += pair
            }
        }

        val build = sharedBuild ?: tomlBuild ?: Sourced(NativeBuild.QUICK, Source.Default)
        val nativeOptions = tomlNative + envNative.map { Sourced(it, Source.Env(ENV_NATIVE_OPTS)) } + inputs.flags.nativeOpts
        if (build.value == NativeBuild.QUICK && nativeOptions.isNotEmpty()) {
            val first = nativeOptions.first()
            problems += ConfigProblem("native.options", first.source, nativeOptions.joinToString(" ") { it.value },
                "native options need build = \"full\": a quick build does not run native-image",
                "set native = { build = \"full\", … } in this [[app]], or pass --native=full",
                // An env/flag option is the same problem for every app: say it once.
                scope = if (first.source is Source.Toml) nameScope else null)
        }
        for ((ek, ev) in envEngine) engine += ek to Sourced(ev, Source.Env(ENV_ENGINE_OPTS))
        engine += flagEngine

        if (name == null || path == null || entry == null) return null
        return EffectiveApp(
            name = name, path = path, entry = entry,
            jvm = tomlJvm + envJvm.map { Sourced(it, Source.Env(ENV_JAVA_OPTS)) } + inputs.flags.jvmOpts,
            nativeBuild = build,
            nativeOptions = nativeOptions,
            engineEntries = engine,
        )
    }

    // ─── individual checks ────────────────────────────────────────────────

    /** `quick` / `full`, or a problem naming the nearest one. */
    private fun nativeBuild(s: Sourced<String>, key: String, problems: MutableList<ConfigProblem>, scope: String?): Sourced<NativeBuild>? {
        NativeBuild.of(s.value.trim())?.let { return Sourced(it, s.source) }
        val near = Suggest.closest(s.value.trim(), NativeBuild.WORDS)
        val example = when (s.source) {
            is Source.Toml -> "native = { build = \"${near ?: "full"}\" }"
            is Source.Env -> "$ENV_NATIVE_BUILD=${near ?: "full"}"
            else -> "--native=${near ?: "full"}"
        }
        problems += ConfigProblem(key, s.source, quote(s.value),
            "must be \"quick\" (the app on the prebuilt runtime, seconds) or \"full\" (native-image builds a runtime for this app)",
            if (near != null) "did you mean `$example`?" else example, scope)
        return null
    }

    /** Empty / whitespace-only / surrounding whitespace. True when the string is clean. */
    private fun checkString(key: String, s: Sourced<String>, problems: MutableList<ConfigProblem>, fixKey: String?, scope: String? = null): Boolean {
        val v = s.value
        val problem = when {
            v.isEmpty() -> "is empty"
            v.isBlank() -> "is only whitespace"
            v != v.trim() -> "has leading or trailing whitespace (it is not trimmed for you)"
            else -> return true
        }
        val fix = when {
            v.isBlank() -> if (s.source is Source.Flag) "give `${(s.source as Source.Flag).flag}` a value, or leave the flag out"
                else "give it a value, or remove the key"
            fixKey != null && s.source is Source.Toml -> "$fixKey = ${quote(v.trim())}"
            else -> "use ${quote(v.trim())}"
        }
        problems += ConfigProblem(key, s.source, quote(v), problem, fix, scope)
        return false
    }

    /** One option string for jvm / native.options. */
    private fun checkOption(key: String, s: Sourced<String>, problems: MutableList<ConfigProblem>, scope: String?) {
        if (!checkString(key, s, problems, fixKey = null, scope = scope)) return
        val parts = s.value.split(Regex("\\s+"))
        if (parts.size > 1) {
            problems += ConfigProblem(key, s.source, quote(s.value),
                "holds ${parts.size} options in one string",
                "write one option per string: ${parts.joinToString(", ", "[", "]") { quote(it) }}", scope)
        }
    }

    /** `k=v` → (k, Sourced(v)). Problems for a missing `=`, an empty side, or a malformed key. */
    private fun parsePair(
        s: Sourced<String>, key: String, problems: MutableList<ConfigProblem>, scope: String?,
        tomlKey: String? = null, tomlValue: String? = null,
    ): Pair<String, Sourced<String>>? {
        val eq = s.value.indexOf('=')
        val k = tomlKey ?: if (eq > 0) s.value.substring(0, eq) else null
        val v = tomlValue ?: if (eq > 0) s.value.substring(eq + 1) else null
        if (k == null || v == null) {
            problems += ConfigProblem(key, s.source, quote(s.value), "is not `option=value`",
                "e.g. engine.Mode=latency", scope)
            return null
        }
        var ok = checkString("$key \"$k\"", Sourced(v, s.source), problems, fixKey = null, scope = scope)
        if (k != k.trim() || !ENGINE_KEY.matches(k)) {
            problems += ConfigProblem(key, s.source, quote(k),
                "is not an engine option name (dotted, like `engine.Mode` or `compiler.InliningRecursionDepth`)",
                Suggest.closest(k.trim(), KNOWN_ENGINE_OPTIONS)?.let { "did you mean `$it`?" } ?: "see `mez config explain engine`", scope)
            ok = false
        }
        return if (ok) k to Sourced(v, s.source) else null
    }

    private fun parseEngineEnv(s: Sourced<String>, problems: MutableList<ConfigProblem>): List<Pair<String, String>> =
        s.value.split(',').map { it.trim() }.mapIndexedNotNull { i, part ->
            if (part.isEmpty()) {
                problems += ConfigProblem(ENV_ENGINE_OPTS, s.source, quote(s.value),
                    "has an empty entry (position ${i + 1})", "separate option=value pairs with single commas")
                null
            } else parsePair(Sourced(part, s.source), ENV_ENGINE_OPTS, problems, scope = null)?.let { it.first to it.second.value }
        }

    private fun checkAppPath(path: Sourced<String>, root: File, problems: MutableList<ConfigProblem>, scope: String) {
        val file = File(path.value).let { if (it.isAbsolute) it else File(root, path.value) }
        val near = { nearestMz(root, path.value) }
        when {
            !path.value.endsWith(".mz") -> problems += ConfigProblem("path", path.source, quote(path.value),
                "is not a .mz file",
                near()?.let { "did you mean path = \"$it\"?" } ?: "point it at the app's .mz source, e.g. \"src/app.mz\"", scope)
            file.isDirectory -> problems += ConfigProblem("path", path.source, quote(path.value),
                "is a directory, not a .mz file",
                near()?.let { "did you mean path = \"$it\"?" } ?: "point it at the app's .mz source", scope)
            !file.isFile -> problems += ConfigProblem("path", path.source, quote(path.value),
                "does not exist (looked for ${file.absolutePath})",
                near()?.let { "did you mean path = \"$it\"?" } ?: "create it, or point path at an existing .mz file", scope)
        }
    }

    /** The project's .mz file closest to [wanted], for a did-you-mean. */
    private fun nearestMz(root: File, wanted: String): String? {
        val skip = setOf(".mez", ".git", ".build", ".deps", "node_modules", "build", "target")
        val all = root.walkTopDown().maxDepth(6)
            .onEnter { it == root || it.name !in skip }
            .filter { it.isFile && it.name.endsWith(".mz") }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .toList()
        if (all.isEmpty()) return null
        val w = wanted.removePrefix("./")
        return all.minByOrNull { Suggest.distance(w, it) }?.takeIf { Suggest.distance(w, it) <= maxOf(3, w.length / 3) }
            ?: all.firstOrNull { File(it).nameWithoutExtension == File(w).nameWithoutExtension }
    }

    private fun checkWritable(key: String, s: Sourced<String>, file: File, problems: MutableList<ConfigProblem>) {
        if (file.exists()) {
            if (!file.isDirectory) problems += ConfigProblem(key, s.source, quote(s.value),
                "is a file, not a directory (${file.absolutePath})", "point it at a directory")
            else if (!file.canWrite()) problems += ConfigProblem(key, s.source, quote(s.value),
                "is not writable (${file.absolutePath})", "fix its permissions, or choose another directory")
            return
        }
        var parent = file.absoluteFile.parentFile
        while (parent != null && !parent.exists()) parent = parent.parentFile
        when {
            parent == null -> problems += ConfigProblem(key, s.source, quote(s.value),
                "cannot be created (${file.absolutePath})", "choose a directory under one you can write to")
            !parent.isDirectory -> problems += ConfigProblem(key, s.source, quote(s.value),
                "cannot be created: ${parent.absolutePath} is a file", "choose another directory")
            !parent.canWrite() -> problems += ConfigProblem(key, s.source, quote(s.value),
                "cannot be created: ${parent.absolutePath} is not writable", "choose a directory under one you can write to")
        }
    }

    // ─── helpers ──────────────────────────────────────────────────────────

    /** `~` / `~/x` → under [home]; relative → under [base]. */
    fun expand(raw: String, base: File, home: File): File {
        val f = when {
            raw == "~" -> home
            raw.startsWith("~/") -> File(home, raw.substring(2))
            else -> File(raw)
        }
        return (if (f.isAbsolute) f else File(base, raw)).normalize().absoluteFile
    }

    /** `MEZZE_JAVA_OPTS` / `MEZZE_NATIVE_OPTS`: whitespace-separated, as a shell would split them. */
    fun splitOpts(s: Sourced<String>): List<String> = s.value.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\t' -> append("\\t")
            '\n' -> append("\\n")
            else -> append(c)
        }
        append('"')
    }

    private fun describe(raw: ManifestScan.Raw): String = when (raw) {
        is ManifestScan.Raw.Str -> quote(raw.value)
        is ManifestScan.Raw.Num -> raw.value.toString()
        is ManifestScan.Raw.StrList -> raw.values.joinToString(", ", "[", "]") { quote(it) }
        is ManifestScan.Raw.Table -> "{ ${raw.entries.keys.joinToString(", ")} }"
        is ManifestScan.Raw.Other -> raw.rendered
    }

    /** A few common Truffle options, only for the did-you-mean on a malformed name. */
    private val KNOWN_ENGINE_OPTIONS = listOf(
        "engine.Mode", "engine.Compilation", "engine.CompilationFailureAction",
        "engine.TraceCompilation", "engine.BackgroundCompilation", "engine.CompilerThreads",
        "engine.FirstTierCompilationThreshold", "engine.LastTierCompilationThreshold",
        "engine.MultiTier", "engine.OSRCompilationThreshold", "compiler.InliningRecursionDepth",
    )
}
