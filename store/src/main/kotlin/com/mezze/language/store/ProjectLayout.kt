package com.mezze.language.store

import java.io.File

/**
 * Single source of truth for the on-disk layout of a Mezze project's
 * tooling metadata directory.
 *
 * Every consumer that reads or writes anywhere under `.mez/` MUST route
 * through here. Hard-coded path literals in callers are bugs: they bypass
 * the [STORE_DIR_ENV] override and they decouple the layout from this
 * file, so future restructures end up missing call sites.
 *
 * ## Layout
 *
 * ```
 * <projectRoot>/.mez/
 *   store/
 *     src.sqlite        user-authored code (apps, libs, internal modules)
 *     stdlib.sqlite     bundled stdlib content, seeded per project (read-only)
 *     deps.sqlite       external deps via `mez sync` (read-only)
 *   native-shell/       cached native-image shells keyed by classpath hash
 *   run/                CBOR scratch passed from native mez to JVM child
 *   profile/            GraalVM profiler / coverage / allocation reports
 * ```
 *
 * ## Override
 *
 * The project store is `[paths] store` in Mezze.toml, `MEZZE_STORE_DIR`, or
 * `--store-dir` (the CLI's config layer resolves those and sets
 * [storeDirOverride]). A child process the CLI spawns gets the resolved
 * directory as [STORE_DIR_ENV]. Either redirects the entire `.mez/` tree —
 * useful for CI shared mounts, Docker volumes, or sandboxing tests. The store's
 * contents never record where it lives: every path inside stays project-relative.
 *
 * ## Why `:store` lives this low
 *
 * The path resolvers are needed by `:interpreter` (RuntimeServer.profile
 * output), `:cli` (WireRunner.run scratch + NativeBuildPath shell cache)
 * and `:store-sqlite` (SQLiteMezzeStore.openProject). `:store` is the
 * only module all three depend on without creating cycles.
 */
object ProjectLayout {

    // ───── env override ─────

    /** When set + non-blank, redirects `.mez/` to that path. */
    const val STORE_DIR_ENV = "MEZZE_STORE_DIR"

    /**
     * Set by the CLI from the resolved configuration; wins over [STORE_DIR_ENV].
     * Null means "not configured" (the env var, then `<projectRoot>/.mez`).
     */
    @Volatile
    @JvmStatic
    var storeDirOverride: File? = null

    /**
     * Set by a process that serves many projects at once (the language server
     * `mez lsp` starts): the store a project's own configuration names
     * (`[paths] store`, `MEZZE_STORE_DIR`), resolved by the CLI's one config
     * resolver, or null for the default. Consulted after [storeDirOverride], so
     * the editor and `mez check` open the same store for a project.
     */
    @Volatile
    @JvmStatic
    var storeDirResolver: ((File) -> File?)? = null

    // ───── top-level layout ─────

    /** The per-project metadata dir. Sits next to `Mezze.toml`. */
    const val PROJECT_DIR = ".mez"

    // ───── subdirs under PROJECT_DIR ─────

    /** Subdir holding the three SQLite content stores. */
    const val STORE_DIR = "store"

    /**
     * Subdir holding cached native-image shells (one entry per
     * `(runtime jar + polyglot deps + optimized flag)` triple). Each
     * shell is a fully-built native binary with the runtime + stdlib
     * snapshot baked in but no user app — user app CBOR is appended at
     * build time.
     */
    const val NATIVE_SHELL_DIR = "native-shell"

    /**
     * Subdir holding CBOR scratch files the native `mez` writes for the
     * JVM child (RuntimeServer) to consume per invocation. Overwritten
     * every `mez dev` / `mez exec` run.
     */
    const val RUN_DIR = "run"

    /**
     * Subdir holding GraalVM profiler / coverage / allocation output.
     * Created on demand by RuntimeServer when the user passes
     * `--profile` / `--coverage` / `--allocations` flags.
     */
    const val PROFILE_DIR = "profile"

    // ───── files under STORE_DIR ─────

    /** User-authored content store. ATTACHed as SQLite's `main`. */
    const val SRC_FILE = "src.sqlite"

    /** Bundled stdlib content store. ATTACHed as `stdlib`. */
    const val STDLIB_FILE = "stdlib.sqlite"

    /** External-deps content store, populated by `mez sync`. ATTACHed as `deps`. */
    const val DEPS_FILE = "deps.sqlite"

    // ───── resolvers ─────

    /**
     * Resolve `<projectRoot>/.mez/`, honoring [storeDirOverride],
     * [storeDirResolver] and [STORE_DIR_ENV]. Used by every other resolver here — do not bypass it.
     */
    fun projectDir(projectRoot: File): File {
        storeDirOverride?.let { return it }
        storeDirResolver?.invoke(projectRoot)?.let { return it }
        val env = System.getenv(STORE_DIR_ENV)?.takeIf { it.isNotBlank() }
        return if (env != null) File(env) else File(projectRoot, PROJECT_DIR)
    }

    /** True when the store is redirected away from `<projectRoot>/.mez`. */
    fun isRedirected(): Boolean =
        storeDirOverride != null || System.getenv(STORE_DIR_ENV)?.isNotBlank() == true

    fun storeDir(projectRoot: File): File =
        File(projectDir(projectRoot), STORE_DIR)

    fun srcFile(projectRoot: File): File =
        File(storeDir(projectRoot), SRC_FILE)

    fun stdlibFile(projectRoot: File): File =
        File(storeDir(projectRoot), STDLIB_FILE)

    fun depsFile(projectRoot: File): File =
        File(storeDir(projectRoot), DEPS_FILE)

    fun nativeShellDir(projectRoot: File): File =
        File(projectDir(projectRoot), NATIVE_SHELL_DIR)

    fun runDir(projectRoot: File): File =
        File(projectDir(projectRoot), RUN_DIR)

    fun profileDir(projectRoot: File): File =
        File(projectDir(projectRoot), PROFILE_DIR)
}
