package com.mezze.language.cli.`package`

import com.akuleshov7.ktoml.Toml
import java.io.File
import java.security.MessageDigest

/**
 * Commit 5 — aggregate `[jars]` entries from every synced package into a
 * single JVM classpath the wire child sees at `-cp` time.
 *
 * The store layout is content-addressed: each jar lives at
 * `<deps>/store/jars/<sha256>/<basename>.jar`. This module walks the
 * project's `Mezze.lock`, reads each resolved package's `Mezze.toml`,
 * parses the `[jars]` table, and produces the list of local jar files.
 *
 * Not required by this commit to actually fetch missing jars — the
 * caller is expected to have run `mez sync` first, so every jar named
 * on the resolved graph is already extracted into the store. Missing
 * jars are LOGGED to stderr and skipped so a partially-primed store
 * still boots; the sha256 mismatch case is a hard warning.
 */
object ResolvedJarsClasspath {

    /** Single jar entry the wire child will add to its classpath. */
    data class JarEntry(
        /** `name` as it appeared in `[jars]` — the map key. */
        val name: String,
        /** URL#sha256 as declared in the source toml. */
        val declaredUrl: String,
        /** sha256 hex (64 chars). */
        val sha256: String,
        /** Absolute path to the extracted jar in the store. */
        val jarPath: File,
    )

    /**
     * A locked/declared artifact that is absent from the local cache or store.
     * Unlike a [Report.warnings] entry this is FATAL for running the project: the
     * classpath would silently be missing a dependency the project pinned, and the
     * failure only resurfaces far downstream as a cryptic runtime error (e.g. a
     * guest language that "just fails to eval"). A `mez sync` fetches it.
     */
    data class Missing(
        /** Maven coordinate or `[jars].<name>` — what the user declared. */
        val coord: String,
        /** Absolute path where the resolver expected to find it. */
        val expectedAt: String,
    )

    /** Result of one lookup pass. */
    data class Report(
        val jars: List<JarEntry>,
        /** Soft problems that did NOT stop us — sha256 mismatch, bad #sha256
         *  shape, unreadable toml/lock. These have their own remedies and leave
         *  a partially-usable classpath; [missing] is the fatal case. */
        val warnings: List<String>,
        /** Pinned artifacts absent from the cache/store — a `mez sync` fixes
         *  every one. The caller must stop rather than boot a degraded runtime. */
        val missing: List<Missing> = emptyList(),
    ) {
        /** Classpath-ready `File.pathSeparator`-joined string, or empty. */
        fun asClasspath(): String =
            if (jars.isEmpty()) "" else jars.joinToString(File.pathSeparator) { it.jarPath.absolutePath }

        /**
         * One consolidated, actionable line for [missing] (plus a short sample of
         * the coordinates), or null when nothing is missing. The caller prefixes
         * its own glyph and prints this instead of one noisy line per jar.
         */
        fun missingSyncMessage(): String? {
            if (missing.isEmpty()) return null
            val n = missing.size
            val noun = if (n == 1) "dependency is" else "dependencies are"
            val sample = missing.map { it.coord }.take(3).joinToString(", ")
            val more = if (n > 3) " (+${n - 3} more)" else ""
            return "$n $noun declared but not fetched — run `mez sync`, then try again.\n" +
                "    missing: $sample$more"
        }
    }

    /**
     * Walk [projectRoot]'s Mezze.lock, collect every jar entry from every
     * resolved package, and verify each one against the local store.
     * Also reads the root project's own `[jars]` from its Mezze.toml —
     * user projects contribute their own JVM deps here too.
     *
     * [lock] stands in for the on-disk Mezze.lock. `mez sync` passes the lock
     * it is ABOUT to write: a provider's install template runs before the
     * file exists, so on a fresh project reading it found nothing.
     */
    fun collect(projectRoot: File, storeRoot: File? = null, lock: MezzeLock? = null): Report {
        val warnings = mutableListOf<String>()
        val missing = mutableListOf<Missing>()
        val entries = mutableListOf<JarEntry>()
        val store = storeRoot ?: defaultStoreRoot()

        // Root project's own jars — they aren't in Mezze.lock (root isn't
        // "resolved from" anywhere), so we always add them separately.
        collectFromToml(File(projectRoot, "Mezze.toml"), store, entries, warnings, missing)

        // Every resolved dep's own jars.
        val lock = lock ?: try {
            readLockFile(File(projectRoot, "Mezze.lock"))
        } catch (e: Exception) {
            warnings += "Mezze.lock: unreadable — ${e.message ?: e.javaClass.simpleName}"
            null
        }
        if (lock != null) {
            for (node in lock.packages) {
                if (node.source == "root") continue
                val tomlFile = tomlForNode(projectRoot, node) ?: continue
                collectFromToml(tomlFile, store, entries, warnings, missing)
            }
            // Every locked maven artifact contributes to the wire
            // classpath too — pinned to the exact file the resolver
            // wrote (relative path under `<deps>/maven/`), with
            // a sha256 re-verification for the same supply-chain guarantee
            // the `[jars]` handler gives.
            collectFromLockMaven(lock.maven, entries, warnings, missing)
        }

        // Dedup on sha256 — the same jar can be declared by both a user
        // project and one of its deps; we want it on the classpath once.
        val distinct = entries.distinctBy { it.sha256 }
        // Dedup missing on coord too — the same pinned jar can be declared by
        // more than one node, and the user only needs to be told once.
        return Report(distinct, warnings, missing.distinctBy { it.coord })
    }

    /** Where Aether wrote the maven-layout cache (`<deps>/maven/`). */
    private fun defaultMavenCacheDir(): File = com.mezze.language.cli.config.DepsDirs.maven

    private fun collectFromLockMaven(
        maven: List<LockedMaven>,
        entries: MutableList<JarEntry>,
        warnings: MutableList<String>,
        missing: MutableList<Missing>,
    ) {
        if (maven.isEmpty()) return
        val cacheDir = defaultMavenCacheDir()
        for (m in maven) {
            val jar = File(cacheDir, m.resolvedFilePath)
            if (!jar.isFile) {
                // A pinned maven jar absent from the cache is fatal for running:
                // record it as `missing` (the caller stops and points at `mez
                // sync`) rather than a warning that would let a degraded runtime
                // boot and fail cryptically later.
                missing += Missing(coord = m.coord, expectedAt = jar.absolutePath)
                continue
            }
            if (System.getenv("MEZZE_SKIP_JAR_VERIFY") != "1") {
                val actual = sha256Hex(jar)
                if (!actual.equals(m.sha256, ignoreCase = true)) {
                    warnings += "[maven].${m.coord}: sha256 mismatch — expected ${m.sha256}, got $actual — skipping (retry 'mez sync --clean')"
                    continue
                }
            }
            entries += JarEntry(name = m.coord, declaredUrl = m.coord, sha256 = m.sha256, jarPath = jar)
        }
    }

    /** Where extracted packages and jars live (`<deps>/store/`, jars under `jars/<sha>/…`). */
    fun defaultStoreRoot(): File = com.mezze.language.cli.config.DepsDirs.store

    // ─── internals ─────────────────────────────

    /**
     * Locate the `Mezze.toml` for a resolved graph node.
     *
     *   - `path` deps: it's under `node.path`.
     *   - `registry` deps: it's under the content-addressed store
     *     (`<store>/<sha>/`); the sha is on `node.checksum`.
     *   - `github` deps: same store, keyed on `commit`-derived sha.
     *
     * Returns null when we can't locate it (broken lock, unfinished
     * sync); the caller downgrades to a warning.
     */
    private fun tomlForNode(projectRoot: File, node: LockedNode): File? {
        return when (node.source) {
            "path" -> {
                val dir = node.path?.let { File(it) } ?: return null
                File(dir, "Mezze.toml").takeIf { it.isFile }
            }
            "registry" -> {
                val checksum = node.checksum?.removePrefix("sha256:") ?: return null
                File(defaultStoreRoot(), "$checksum/Mezze.toml").takeIf { it.isFile }
            }
            "github" -> {
                // Commit 3 records the resolved commit sha; the store dir
                // is keyed on the same value. When the LockedNode isn't
                // github-shaped yet (older lock), just symlink-fallback.
                val commit = node.commit
                if (commit != null) {
                    File(defaultStoreRoot(), "$commit/Mezze.toml").takeIf { it.isFile }
                } else {
                    // Fallback: use the symlink `.deps/mezze/<module>-<ref>/`
                    // (dir named by the module spelling, `-`→`_`).
                    node.ref?.let { r ->
                        val m = com.mezze.language.cli.`package`.packageNameToModule(node.name)
                        File(projectRoot, ".deps/mezze/$m-$r/Mezze.toml").takeIf { it.isFile }
                    }
                }
            }
            else -> null
        }
    }

    /**
     * Parse [tomlFile] and extract every `[jars]` entry into [entries].
     * Missing store artifacts + bad sha256 shape are recorded in
     * [warnings]; the caller may still boot with a partial classpath.
     */
    private fun collectFromToml(
        tomlFile: File,
        storeRoot: File,
        entries: MutableList<JarEntry>,
        warnings: MutableList<String>,
        missing: MutableList<Missing>,
    ) {
        if (!tomlFile.isFile) return
        val toml = try {
            Toml.decodeFromString(MezzeToml.serializer(), tomlFile.readText())
        } catch (e: Exception) {
            warnings += "${tomlFile.absolutePath}: unreadable — ${e.message ?: e.javaClass.simpleName}"
            return
        }
        for ((name, spec) in toml.jars) {
            val sha = spec.substringAfter("#sha256:", missingDelimiterValue = "")
            if (sha.length != 64 || !sha.all { it.isHexChar() }) {
                warnings += "${tomlFile.absolutePath}: [jars].$name: bad #sha256 in '$spec'"
                continue
            }
            val jarDir = File(storeRoot, "jars/$sha")
            val jar = firstJarIn(jarDir)
            if (jar == null) {
                // Declared but not fetched — fatal, same as a missing maven jar.
                missing += Missing(coord = "[jars].$name", expectedAt = jarDir.absolutePath)
                continue
            }
            // Verify. Reading + hashing a jar takes ~a few ms; still under
            // the 100ms budget for a normal-sized project. Skippable by
            // env var if a very large project makes this hurt.
            if (System.getenv("MEZZE_SKIP_JAR_VERIFY") != "1") {
                val actual = sha256Hex(jar)
                if (!actual.equals(sha, ignoreCase = true)) {
                    warnings += "${tomlFile.absolutePath}: [jars].$name: sha256 mismatch — " +
                        "expected $sha, got $actual — skipping (retry 'mez sync --clean')"
                    continue
                }
            }
            entries += JarEntry(name = name, declaredUrl = spec, sha256 = sha, jarPath = jar)
        }
    }

    private fun firstJarIn(dir: File): File? =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".jar") }?.firstOrNull()

    private fun Char.isHexChar(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun sha256Hex(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
