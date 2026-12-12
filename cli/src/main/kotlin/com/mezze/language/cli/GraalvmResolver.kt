package com.mezze.language.cli

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Resolve which JDK / GraalVM mez will run on, and classify what it can do
 * (interpreter only, JIT, native-image), so every command can degrade with a
 * clear warning instead of crashing when the host GraalVM doesn't match.
 *
 * mez is NOT a package manager: the user's own GraalVM — from Nix, brew,
 * sdkman, a manual tarball, wherever — always wins. We only *detect* it. A
 * GraalVM mez fetched into ~/.mezze/graalvm/<line> (opt-in, never automatic) is
 * the LAST resort, so a hand-installed one is never shadowed.
 *
 * Precedence (first usable wins):
 *   1. MEZZE_GRAALVM_HOME   explicit override (Nix / manual point here)
 *   2. GRAALVM_HOME         environment already set one
 *   3. MEZZE_JAVA_HOME      mez-specific JDK override (legacy; kept working)
 *   4. JAVA_HOME
 *   5. `java` on PATH
 *   6. ~/.mezze/graalvm/<line>   what mez fetched, if present
 *
 * The distribution ladder this classification drives:
 *   - any JDK 21+            → run in the interpreter (always works, no JIT)
 *   - GraalVM, matching line → JIT + native-image
 *   - GraalVM, other line    → cannot run; an error naming the version to install
 *   - < 21 / none            → cannot run; a clear error, not a trace
 */
object GraalvmResolver {

    /** What a resolved JDK can do. */
    enum class Kind {
        /** GraalVM whose line matches BuildInfo.GRAAL_LINE — JIT + native-image. */
        GRAALVM_MATCHING,
        /** GraalVM, but a different line — runs; JIT/native may degrade. */
        GRAALVM_OTHER_LINE,
        /** A plain JDK 21+ — interpreter only, no Truffle JIT. */
        PLAIN_JDK,
        /** Found a JDK but < 21 — cannot run the runtime (needs Loom). */
        TOO_OLD,
        /** No usable JDK found at all. */
        NONE,
    }

    /**
     * The outcome of resolution. [home] is the JDK home (…/bin/java lives under
     * it); [javaExe] the executable to launch. [jit]/[native] say what's
     * available. [degradeReason] is a one-line, user-facing explanation set
     * whenever we're not at full capability (null iff GRAALVM_MATCHING).
     */
    data class Resolved(
        val kind: Kind,
        val home: File?,
        val javaExe: File?,
        val version: String?,
        val majorVersion: Int?,
        val graalLine: String?,
        val jit: Boolean,
        val native: Boolean,
        val degradeReason: String?,
        val source: String,  // which precedence step matched (for `mez doctor`)
    ) {
        val canRun: Boolean get() = kind != Kind.NONE && kind != Kind.TOO_OLD
    }

    /** A single candidate JDK home plus where it came from, before probing. */
    private data class Candidate(val home: File, val source: String)

    /** The mez-managed provisioning slot for the wanted line (last-resort). */
    fun managedGraalvmDir(line: String = BuildInfo.GRAAL_LINE): File =
        File(File(MezzeHome.home, "graalvm"), line)

    /** Resolve the JDK/GraalVM per the precedence chain and classify it. */
    fun resolve(): Resolved = select(candidates().mapNotNull { probe(it) })

    /**
     * Which probed JDK to run on, given the candidates in precedence order.
     *
     * Separate from [resolve] because it is the whole decision and it has no I/O:
     * [resolve] shells out to `java -version` for each candidate, which a test
     * cannot arrange, while the RULE is what can go wrong.
     *
     *  1. An EXPLICIT `MEZZE_GRAALVM_HOME` wins outright, even when it degrades —
     *     that is what naming a JDK means.
     *  2. Otherwise a MATCHING-line GraalVM, wherever it sits. This used to be
     *     "the first candidate that probes", so a cross-line `JAVA_HOME` beat the
     *     matching GraalVM mez had installed into `~/.mezze/graalvm/<line>` and a
     *     machine that HAD the right one still ran degraded.
     *  3. Otherwise the first that probes at all.
     */
    internal fun select(probed: List<Resolved>): Resolved {
        probed.firstOrNull { it.source == "MEZZE_GRAALVM_HOME" }?.let { return it }
        probed.firstOrNull { it.kind == Kind.GRAALVM_MATCHING }?.let { return it }
        probed.firstOrNull()?.let { return it }
        return Resolved(
            kind = Kind.NONE, home = null, javaExe = null, version = null,
            majorVersion = null, graalLine = null, jit = false, native = false,
            degradeReason = "no JDK found — mez needs a JDK 21+ (GraalVM for JIT/native)",
            source = "none",
        )
    }

    /** Candidate homes in precedence order; only ones that look like a JDK. */
    private fun candidates(): List<Candidate> {
        val out = mutableListOf<Candidate>()
        fun addHome(home: String?, source: String) {
            if (home.isNullOrBlank()) return
            val dir = File(home)
            if (File(dir, "bin/java").canExecute()) out += Candidate(dir, source)
        }
        addHome(System.getenv("MEZZE_GRAALVM_HOME"), "MEZZE_GRAALVM_HOME")
        addHome(System.getenv("GRAALVM_HOME"), "GRAALVM_HOME")
        addHome(System.getenv("MEZZE_JAVA_HOME"), "MEZZE_JAVA_HOME")
        addHome(System.getenv("JAVA_HOME"), "JAVA_HOME")
        findOnPath("java")?.let { java ->
            // …/bin/java → home is two parents up.
            java.parentFile?.parentFile?.let { out += Candidate(it, "PATH") }
        }
        val managed = managedGraalvmDir()
        if (File(managed, "bin/java").canExecute()) out += Candidate(managed, "~/.mezze/graalvm")
        return out
    }

    /** Probe one candidate with `java -version`; null if it can't be probed. */
    private fun probe(candidate: Candidate): Resolved? {
        val java = File(candidate.home, "bin/java")
        if (!java.canExecute()) return null
        val output = runVersion(java) ?: return null
        val versionStr = Regex("""version "([^"]+)"""").find(output)?.groupValues?.get(1)
            ?: return null
        val major = parseMajor(versionStr) ?: return null
        val isGraal = output.contains("GraalVM", ignoreCase = true)
        val graalRelease = if (isGraal) graalReleaseOf(output) ?: versionStr else null
        val line = graalRelease?.split(".")?.take(2)?.joinToString(".")

        if (major < 21) {
            return Resolved(
                kind = Kind.TOO_OLD, home = candidate.home, javaExe = java, version = versionStr,
                majorVersion = major, graalLine = line, jit = false, native = false,
                degradeReason = "JDK $versionStr is too old — mez needs 21+ (Loom virtual threads)",
                source = candidate.source,
            )
        }

        return when {
            isGraal && line == BuildInfo.GRAAL_LINE -> Resolved(
                kind = Kind.GRAALVM_MATCHING, home = candidate.home, javaExe = java,
                version = versionStr, majorVersion = major, graalLine = line,
                jit = true, native = hasNativeImage(candidate.home),
                degradeReason = null, source = candidate.source,
            )
            // A CROSS-LINE GraalVM cannot run mez at all: its libgraal is locked
            // to its own line, and the child JVM dies with "Could not initialize
            // class com.oracle.truffle.api.Truffle". See [runFailure].
            //
            // `native` stays as found: `native-image` is a separate binary that
            // does not go through Truffle init, so a cross-line one is not known
            // to be broken, and claiming otherwise would block a build that works.
            isGraal -> Resolved(
                kind = Kind.GRAALVM_OTHER_LINE, home = candidate.home, javaExe = java,
                version = graalRelease, majorVersion = major, graalLine = line,
                jit = false, native = hasNativeImage(candidate.home),
                degradeReason = "GraalVM $graalRelease does not match the GraalVM mez was built with " +
                    "(${BuildInfo.GRAAL_VERSION}); `mez dev` needs a ${BuildInfo.GRAAL_LINE}.x",
                source = candidate.source,
            )
            else -> Resolved(
                kind = Kind.PLAIN_JDK, home = candidate.home, javaExe = java,
                version = versionStr, majorVersion = major, graalLine = null,
                jit = false, native = false,
                degradeReason = "JDK $versionStr is not GraalVM — running in the interpreter " +
                    "(no JIT); install GraalVM ${BuildInfo.GRAAL_LINE} for full speed",
                source = candidate.source,
            )
        }
    }

    /**
     * The GraalVM release `java -version` names ("GraalVM CE 25.6.5.1+2.1" → "25.6.5.1"),
     * which is not the JDK version it prints first: that GraalVM calls its JDK 25.0.5.1.
     */
    internal fun graalReleaseOf(versionOutput: String): String? =
        Regex("""GraalVM (?:CE |EE |Community )?(\d+(?:\.\d+)+)""").find(versionOutput)?.groupValues?.get(1)

    /** Why the runtime cannot start on [resolved], and what to do; null if it can. */
    fun runFailure(resolved: Resolved): MezzeCliError? {
        if (resolved.kind != Kind.GRAALVM_OTHER_LINE) return null
        return MezzeCliError(
            "GraalVM version mismatch: mez was built with GraalVM ${BuildInfo.GRAAL_VERSION}, " +
                "but found ${resolved.version} at ${resolved.home} (from ${resolved.source})",
            hint = "install GraalVM ${BuildInfo.GRAAL_LINE}.x with `mez setup graalvm`, " +
                "or set MEZZE_GRAALVM_HOME to one you have",
        )
    }

    /** Does this GraalVM home ship native-image? (needed for `mez build --native`) */
    private fun hasNativeImage(home: File): Boolean =
        File(home, "bin/native-image").canExecute() ||
            File(home, "bin/native-image.cmd").canExecute()

    private fun runVersion(java: File): String? = versionOf(java, File(File(MezzeHome.home, "cache"), "java-version.properties"), ::runJavaVersion)

    /**
     * `java -version`'s output for [java], kept in [cacheFile] — every build asked
     * each candidate JDK, ~50 ms a process. Kept under the executable's real path
     * and VALIDATED on every read against what identifies an installation: the
     * executable's size and modification time and the content of its home's
     * `release` file (which names the version). Anything different runs [run] again.
     */
    internal fun versionOf(exe: File, cacheFile: File, run: (File) -> String?): String? {
        val real = try { exe.canonicalFile } catch (_: Exception) { exe }
        val home = real.parentFile?.parentFile
        val release = home?.let { File(it, "release") }?.takeIf { it.isFile }?.let { f ->
            try { java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes())) } catch (_: Exception) { null }
        } ?: "-"
        val stamp = "${real.length()}:${real.lastModified()}:$release"
        val props = java.util.Properties()
        try { if (cacheFile.isFile) cacheFile.inputStream().use { props.load(it) } } catch (_: Exception) { props.clear() }
        val key = real.path
        props.getProperty(key)?.let { v ->
            val sep = v.indexOf('|')
            if (sep > 0 && v.substring(0, sep) == stamp) return String(java.util.Base64.getDecoder().decode(v.substring(sep + 1)))
        }
        val out = run(exe) ?: return null
        props.setProperty(key, stamp + "|" + java.util.Base64.getEncoder().encodeToString(out.toByteArray()))
        try {
            cacheFile.parentFile?.mkdirs()
            // Written aside and moved, so a concurrent build reads the old file or the new one, never half of one.
            val tmp = File(cacheFile.parentFile, cacheFile.name + "." + ProcessHandle.current().pid() + ".tmp")
            tmp.outputStream().use { props.store(it, null) }
            java.nio.file.Files.move(tmp.toPath(), cacheFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) { }
        return out
    }

    private fun runJavaVersion(java: File): String? = try {
        val proc = ProcessBuilder(java.absolutePath, "-version")
            .redirectErrorStream(true)  // `java -version` prints to stderr
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        if (!proc.waitFor(5, TimeUnit.SECONDS)) { proc.destroyForcibly(); null } else out
    } catch (_: Exception) { null }

    private fun parseMajor(version: String): Int? {
        val first = version.substringBefore('.').toIntOrNull() ?: return null
        if (first == 1) return version.substringAfter('.').substringBefore('.').toIntOrNull()
        return first
    }

    private fun findOnPath(exe: String): File? {
        val path = System.getenv("PATH") ?: return null
        for (dir in path.split(File.pathSeparator)) {
            val f = File(dir, exe)
            if (f.canExecute()) return f
        }
        return null
    }

    /**
     * Emit a one-line degrade warning to stderr if this resolution isn't at
     * full capability. Graceful (a ⚠ line + a pointer to `mez doctor`), never a
     * crash. Called once per run/build entry. Silent when GRAALVM_MATCHING.
     */
    fun warnIfDegraded(resolved: Resolved) {
        val reason = resolved.degradeReason ?: return
        val msg = com.mezze.language.cli.commands.CliMessages()
        System.err.println(msg.warning(reason, "see `mez doctor` for setup options"))
    }

    /**
     * Enforce CI strictness flags: `--require-jit` fails unless JIT is
     * available; `--require-native` fails unless native-image is. Returns a
     * MezzeCliError-ready message, or null when the requirement is met (or not
     * requested). Turns a would-be warning into a hard failure for CI.
     */
    fun requirementFailure(resolved: Resolved, requireJit: Boolean, requireNative: Boolean): String? {
        if (requireNative && !resolved.native) {
            return "--require-native: no GraalVM ${BuildInfo.GRAAL_LINE} with native-image found " +
                "(have: ${resolved.version ?: "no JDK"})"
        }
        if (requireJit && !resolved.jit) {
            return "--require-jit: no GraalVM found for JIT (have: ${resolved.version ?: "no JDK"})"
        }
        return null
    }
}
