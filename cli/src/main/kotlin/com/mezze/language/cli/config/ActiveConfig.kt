package com.mezze.language.cli.config

import com.mezze.language.cli.MezzeHome
import java.io.File

/**
 * The configuration this process resolved, and the process-wide places it is
 * applied: [MezzeHome.home], the dependency cache ([DepsDirs]) and the project
 * store ([com.mezze.language.store.ProjectLayout]).
 *
 * `main` resolves and validates once, up front, and [install]s the result. A
 * command called directly (a unit test, `ExecCommand` forwarding to
 * `DevCommand`) asks [forProject], which returns the installed config when it is
 * for the same project and otherwise resolves — and validates — now.
 */
object ActiveConfig {
    @Volatile
    var current: EffectiveConfig? = null
        private set

    /** The flags `main` parsed, kept so a re-resolution for another root sees them too. */
    @Volatile
    var flags: ConfigFlags = ConfigFlags.EMPTY
        private set

    fun install(config: EffectiveConfig, flags: ConfigFlags = this.flags) {
        current = config
        this.flags = flags
        val p = config.paths
        // Only a NON-default value becomes an override: the defaults are what the
        // un-configured code paths compute anyway, and a stale override left by
        // one project must never leak into the next (tests run many in one JVM).
        MezzeHome.homeOverride = p.home.value.takeIf { p.home.source != Source.Default }
        DepsDirs.rootOverride = p.deps.value.takeIf { p.deps.source != Source.Default }
        com.mezze.language.store.ProjectLayout.storeDirOverride =
            p.store.value.takeIf { p.store.source != Source.Default }
    }

    /** True once `main` has installed the configuration for this process. */
    @Volatile
    private var installedByMain = false

    /** `main`'s up-front resolution: every later [forProject] for the same project reuses it. */
    fun installFromMain(config: EffectiveConfig, flags: ConfigFlags) {
        install(config, flags)
        installedByMain = true
    }

    /**
     * The validated configuration for the project at [root]. Throws
     * [ConfigError] listing every problem when it is invalid.
     *
     * Under `main` this is the configuration it already resolved (the flags were
     * stripped from the command's args by then). Called directly — a test, or a
     * command run without `main` — it resolves from [args] every time, so no
     * earlier call's flags can leak into this one.
     */
    fun forProject(root: File, args: List<String> = emptyList()): EffectiveConfig {
        val have = current
        if (installedByMain && have?.projectRoot?.canonicalFile == root.canonicalFile) return have!!
        val flags = if (installedByMain) this.flags else ConfigFlags.parse(args)
        val config = resolve(root, flags, File(System.getProperty("user.dir")))
        install(config, flags)
        return config
    }

    /** Resolve + validate against the real environment. */
    fun resolve(root: File?, flags: ConfigFlags, cwd: File): EffectiveConfig {
        val manifest = root?.let { File(it, "Mezze.toml") }?.takeIf { it.isFile }
        return ConfigResolver.resolveOrThrow(ConfigResolver.Inputs(
            projectRoot = manifest?.parentFile,
            manifestText = manifest?.readText(),
            env = System.getenv(),
            flags = flags,
            cwd = cwd,
            userHome = File(System.getProperty("user.home")),
        ))
    }

    /**
     * Environment a child process (the `mez dev` runtime) needs so that it sees
     * the same locations: the project store when it is not the default.
     */
    fun childEnv(): Map<String, String> {
        val store = current?.paths?.store ?: return emptyMap()
        return if (store.source == Source.Default) emptyMap()
        else mapOf(ConfigResolver.ENV_STORE_DIR to store.value.absolutePath)
    }

    /**
     * For a process that serves many projects (`mez lsp`): every project's store
     * is the one its own configuration names, resolved here (Mezze.toml's
     * `[paths] store`, then `MEZZE_STORE_DIR` over it) exactly as `mez check`
     * resolves it from that project, so the editor and the CLI share one store.
     * A configuration problem is `mez check`'s to report, not the editor's.
     */
    fun installPerProjectStore() {
        com.mezze.language.store.ProjectLayout.storeDirResolver = { root -> storeFor(root) }
    }

    /** The store [root]'s configuration names, or null for the default `<root>/.mez`. */
    fun storeFor(root: File): File? {
        val store = ConfigResolver.resolve(ConfigResolver.Inputs(
            projectRoot = root,
            manifestText = File(root, "Mezze.toml").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() },
            env = System.getenv(),
            flags = ConfigFlags.EMPTY,
            cwd = File(System.getProperty("user.dir")),
            userHome = File(System.getProperty("user.home")),
        )).config.paths.store
        return store.value.takeIf { store.source != Source.Default }
    }

    /** For tests: forget everything installed. */
    fun reset() {
        current = null
        installedByMain = false
        flags = ConfigFlags.EMPTY
        MezzeHome.homeOverride = null
        DepsDirs.rootOverride = null
        com.mezze.language.store.ProjectLayout.storeDirOverride = null
        com.mezze.language.store.ProjectLayout.storeDirResolver = null
    }
}

/**
 * The shared dependency cache (`[paths] deps`, `MEZZE_DEPS_DIR`, `--deps-dir`;
 * default `<home>/cache`). Everything fetched for dependencies lives under it:
 *
 *     <deps>/            downloaded package archives
 *     <deps>/maven/      `[maven]` artifacts (Aether's maven layout)
 *     <deps>/git/        `github:` dependency clones
 *     <deps>/store/      content-addressed packages (`<sha>/`) and jars (`jars/<sha>/`)
 */
object DepsDirs {
    @Volatile
    var rootOverride: File? = null

    val root: File
        get() = rootOverride
            ?: System.getenv(ConfigResolver.ENV_DEPS_DIR)?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File(MezzeHome.home, "cache")

    val maven: File get() = File(root, "maven")
    val git: File get() = File(root, "git")
    val store: File get() = File(root, "store")
}
