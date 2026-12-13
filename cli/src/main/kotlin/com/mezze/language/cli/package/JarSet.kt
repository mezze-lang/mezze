package com.mezze.language.cli.`package`

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * The ONE artifact a project's resolved jars become: every `[jars]` / `[maven]`
 * jar the graph pins, packed into a single jar, plus the launchers its providers
 * declare (`[polyglot.provider.launchers.<name>]`) as `bin/<name>`. `mez sync`
 * (a provider install's `{launcher.<name>}`), `mez dev` (the runtime's
 * classpath) and `mez build` (the jar a built app ships, the jar a native image
 * is built from) all use this, and only this; none of them assembles a jar list
 * of its own.
 *
 * Content-addressed in the dependency store, next to the jars it is made of:
 *
 *     <deps>/store/jarsets/<key>/deps.jar        the merged jar
 *     <deps>/store/jarsets/<key>/bin/<name>      a provider's launcher (sh)
 *     <deps>/store/jarsets/<key>/bin/<name>.bat  the same, for Windows
 *
 * `<key>` hashes the layout version, the runtime jar's content (what is left
 * out depends on it) and every input jar's sha256 in classpath order (which
 * duplicate wins depends on it).
 *
 * What the merge does, and why:
 *  - an entry the runtime jar already has is left out: the runtime jar is
 *    first on every classpath this jar joins, so it was the one loaded anyway
 *    (a language's jars bring their own truffle-api and polyglot, which the
 *    runtime bundles);
 *  - between input jars, the first one's entry wins — classpath order;
 *  - `META-INF/services/` files are concatenated (minus providers the runtime's
 *    file of the same name already lists): ServiceLoader reads every copy on a
 *    classpath, so dropping any but the first would lose providers;
 *  - jar signatures (`.SF` / `.RSA` / `.DSA` / `.EC` / `SIG-` files directly
 *    under `META-INF`) are dropped: they sign
 *    the jar they came from, and a signed jar's would refuse to load from a
 *    jar whose other entries they do not cover;
 *  - `module-info.class` (any version) is dropped: this is a classpath jar;
 *  - `META-INF/versions/` entries are kept only from a jar that was
 *    Multi-Release (in one that was not they were inert, and would not stay so)
 *    and only beside their own base entry, never overriding another jar's;
 *  - a fresh manifest (`Multi-Release: true` when any versioned entry stayed).
 *
 * Deterministic: entries sorted by name (manifest first), each at one fixed time,
 * data copied raw (never re-compressed), so the same inputs give the same bytes.
 * Written to a temporary file and renamed into place, so concurrent syncs and
 * builds never see half a jar.
 *
 * A launcher is written only by `mez sync`, which passes the java to bake in.
 * It execs that java with the runtime jar and this directory's deps.jar on the
 * classpath, runs the provider's `main`, and passes the provider's `self`
 * argument with `{self}` = the launcher's own absolute path — so a program that
 * records "the interpreter I am" (and writes it into what it installs, e.g.
 * shebangs) records a file that exists and runs. A sync under another java or
 * runtime jar path rewrites it in place, so such recorded paths keep working.
 * Nothing here is shipped: a built app carries deps.jar only, at a path
 * relative to its own launcher.
 */
object JarSet {
    /** Bump when the merge rules change: old directories stay, a new key is used. */
    const val LAYOUT = 1
    const val JAR_NAME = "deps.jar"

    /** A provider's launcher: `bin/<name>` running [main], told its own path by [self] (`{self}`). */
    data class Launcher(val name: String, val main: String, val self: String? = null)

    /**
     * The launcher's JVM options: the native-access / Unsafe permissions the
     * runtime itself runs with (WireRunner.jvmArgs — the runtime jar needs Java
     * 25, so both are known flags), which keep the JDK's warnings out of every
     * launched program's stderr. Nothing else: no heap or GC choice of ours.
     */
    private val JVM_OPTS = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "--sun-misc-unsafe-memory-access=allow",
        "-Dpolyglot.engine.WarnInterpreterOnly=false",
    )

    data class Bundle(
        val dir: File,
        /** The merged jar. */
        val jar: File,
        /** The launchers written for this platform, by name. */
        val launchers: Map<String, File> = emptyMap(),
    )

    fun root(store: File = ResolvedJarsClasspath.defaultStoreRoot()): File = File(store, "jarsets")

    /**
     * The bundle for [jars] (classpath order) beside [runtimeJar], made if it is
     * not there yet; null when there are no jars. With a [java], each of
     * [launchers] is written (or refreshed) too; a launcher whose main class is
     * in neither deps.jar nor the runtime jar is an error, not a launcher that
     * fails when run.
     */
    fun ensure(
        jars: List<ResolvedJarsClasspath.JarEntry>,
        runtimeJar: File,
        launchers: List<Launcher> = emptyList(),
        java: File? = null,
        store: File = ResolvedJarsClasspath.defaultStoreRoot(),
        log: (String) -> Unit = {},
    ): Bundle? {
        if (jars.isEmpty()) return null
        val runtimeSha = sha256(runtimeJar)
        val key = key(runtimeSha, jars.map { it.sha256.lowercase() })
        val dir = File(root(store), key)
        val jar = File(dir, JAR_NAME)
        if (!jar.isFile) {
            log("packing ${jars.size} dependency jar${if (jars.size == 1) "" else "s"} into one → ${jar.absolutePath}")
            dir.mkdirs()
            val tmp = File.createTempFile(".$JAR_NAME-", ".tmp", dir)
            try {
                merge(jars.map { it.jarPath }, runtimeJar, tmp)
                Files.move(tmp.toPath(), jar.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                tmp.delete()
            }
        }
        val written = LinkedHashMap<String, File>()
        if (java != null) for (l in launchers) {
            val entry = l.main.replace('.', '/') + ".class"
            require(hasEntry(jar, entry) || hasEntry(runtimeJar, entry)) {
                "launcher '${l.name}': main class ${l.main} is in none of the dependency jars"
            }
            written[l.name] = writeLauncher(dir, l, java, runtimeJar)
        }
        return Bundle(dir, jar, written)
    }

    internal fun key(runtimeSha: String, jarShas: List<String>): String {
        val d = MessageDigest.getInstance("SHA-256")
        d.update("jarset-v$LAYOUT\n".toByteArray())
        d.update("runtime:$runtimeSha\n".toByteArray())
        for (s in jarShas) d.update("jar:$s\n".toByteArray())
        return hex(d.digest()).take(32)
    }

    /** What [merge] did, for tests and the curious. */
    data class MergeStats(val kept: Int, val inRuntime: Int, val duplicates: Int, val signatures: Int)

    /** Merge [inputs] (classpath order) into [out], leaving out what [runtimeJar] provides. */
    internal fun merge(inputs: List<File>, runtimeJar: File, out: File): MergeStats {
        val runtimeNames = HashSet<String>()
        val runtimeServices = HashMap<String, Set<String>>()
        ZipFile.builder().setFile(runtimeJar).get().use { rt ->
            for (e in rt.entries) {
                runtimeNames += e.name
                if (isServiceFile(e.name)) runtimeServices[e.name] = serviceLines(rt.getInputStream(e).readBytes()).toSet()
            }
        }

        val zips = inputs.map { ZipFile.builder().setFile(it).get() }
        try {
            // name -> (jar index, entry) for every entry that goes in as-is.
            val chosen = HashMap<String, Pair<Int, ZipArchiveEntry>>()
            val versioned = ArrayList<Triple<Int, ZipArchiveEntry, String>>()  // (jar, entry, base name)
            val services = LinkedHashMap<String, LinkedHashSet<String>>()
            var inRuntime = 0; var duplicates = 0; var signatures = 0

            for ((i, z) in zips.withIndex()) {
                val multiRelease = isMultiRelease(z)
                for (e in z.entries) {
                    val name = e.name
                    when {
                        name == "META-INF/" || name == MANIFEST || name == "META-INF/INDEX.LIST" -> {}
                        isSignature(name) -> signatures++
                        name == "module-info.class" || (name.startsWith(VERSIONS) && name.endsWith("/module-info.class")) -> {}
                        isServiceFile(name) ->
                            services.getOrPut(name) { LinkedHashSet() } += serviceLines(z.getInputStream(e).readBytes())
                        name.startsWith(VERSIONS) -> {
                            val base = name.removePrefix(VERSIONS).substringAfter('/', "")
                            if (multiRelease && base.isNotEmpty()) versioned += Triple(i, e, base)
                        }
                        name in runtimeNames -> inRuntime++
                        name in chosen -> duplicates++
                        else -> chosen[name] = i to e
                    }
                }
            }
            var multiRelease = false
            for ((i, e, base) in versioned) {
                val name = e.name
                when {
                    name in runtimeNames || base in runtimeNames -> inRuntime++
                    name in chosen -> duplicates++
                    // Only beside its own jar's base entry: never let one jar's
                    // overlay replace a class another jar won.
                    chosen[base]?.first.let { it != null && it != i } -> duplicates++
                    else -> { chosen[name] = i to e; if (!e.isDirectory) multiRelease = true }
                }
            }

            val manifest = buildString {
                append("Manifest-Version: 1.0\r\n")
                if (multiRelease) append("Multi-Release: true\r\n")
                append("Created-By: mez (merged dependency jar)\r\n\r\n")
            }.toByteArray()
            val serviceBytes = services.mapNotNull { (name, lines) ->
                val left = lines.filter { it !in runtimeServices[name].orEmpty() }
                if (left.isEmpty()) null else name to (left.joinToString("\n", postfix = "\n")).toByteArray()
            }.toMap()

            val time = fixedTime()
            ZipArchiveOutputStream(out).use { zos ->
                zos.setLevel(java.util.zip.Deflater.BEST_SPEED)
                fun putBytes(name: String, bytes: ByteArray) {
                    zos.putArchiveEntry(ZipArchiveEntry(name).apply { setTime(time) })
                    zos.write(bytes)
                    zos.closeArchiveEntry()
                }
                zos.putArchiveEntry(ZipArchiveEntry("META-INF/").apply { setTime(time) })
                zos.closeArchiveEntry()
                putBytes(MANIFEST, manifest)
                val names = (chosen.keys + serviceBytes.keys).toSortedSet()
                names.remove("META-INF/")
                for (name in names) {
                    serviceBytes[name]?.let { putBytes(name, it); continue }
                    val (i, e) = chosen.getValue(name)
                    val copy = ZipArchiveEntry(e).apply {
                        setExtraFields(emptyArray())
                        comment = null
                        setTime(time)
                    }
                    zips[i].getRawInputStream(e).use { raw -> zos.addRawArchiveEntry(copy, raw) }
                }
            }
            return MergeStats(chosen.size + serviceBytes.size, inRuntime, duplicates, signatures)
        } finally {
            zips.forEach { runCatching { it.close() } }
        }
    }

    /** The sh launcher's text. Pure — unit-tested. */
    internal fun unixLauncher(l: Launcher, java: File, runtimeJar: File, depsJar: File, self: File): String = """
        #!/bin/sh
        # Generated by mez: `${l.name}`, a launcher its provider declares, over the merged dependency jar beside it.
        # The java and runtime jar are those of the toolchain that last ran `mez sync`.
        exec ${q(java.absolutePath)} ${JVM_OPTS.joinToString(" ")} -cp ${q(runtimeJar.absolutePath + ":" + depsJar.absolutePath)} ${l.main}${selfArg(l, self) { " " + q(it) }} "${'$'}@"
    """.trimIndent() + "\n"

    /** The Windows launcher's text. Pure — unit-tested. */
    internal fun windowsLauncher(l: Launcher, java: File, runtimeJar: File, depsJar: File, self: File): String = """
        @echo off
        REM Generated by mez: `${l.name}`, a launcher its provider declares, over the merged dependency jar beside it.
        "${java.absolutePath}" ${JVM_OPTS.joinToString(" ")} -cp "${runtimeJar.absolutePath};${depsJar.absolutePath}" ${l.main}${selfArg(l, self) { " \"" + it + "\"" }} %*
    """.trimIndent().replace("\n", "\r\n") + "\r\n"

    private fun selfArg(l: Launcher, self: File, quote: (String) -> String): String =
        l.self?.let { quote(it.replace("{self}", self.absolutePath)) } ?: ""

    private fun writeLauncher(dir: File, l: Launcher, java: File, runtimeJar: File): File {
        val bin = File(dir, "bin").apply { mkdirs() }
        val jar = File(dir, JAR_NAME)
        val sh = File(bin, l.name)
        val bat = File(bin, "${l.name}.bat")
        writeIfChanged(sh, unixLauncher(l, java, runtimeJar, jar, sh), executable = true)
        writeIfChanged(bat, windowsLauncher(l, java, runtimeJar, jar, bat), executable = false)
        val windows = System.getProperty("os.name").lowercase().contains("windows")
        return if (windows) bat else sh
    }

    private fun writeIfChanged(f: File, text: String, executable: Boolean) {
        if (f.isFile && f.canExecute() == executable && runCatching { f.readText() }.getOrNull() == text) return
        val tmp = File.createTempFile(".${f.name}-", ".tmp", f.parentFile)
        try {
            tmp.writeText(text)
            if (executable) tmp.setExecutable(true, false)
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }

    private const val MANIFEST = "META-INF/MANIFEST.MF"
    private const val VERSIONS = "META-INF/versions/"

    private fun isServiceFile(name: String) =
        name.startsWith("META-INF/services/") && !name.endsWith("/") && name.count { it == '/' } == 2

    private fun isSignature(name: String): Boolean {
        if (!name.startsWith("META-INF/") || name.count { it == '/' } != 1) return false
        val file = name.removePrefix("META-INF/")
        val upper = file.uppercase()
        return upper.startsWith("SIG-") || upper.endsWith(".SF") || upper.endsWith(".RSA") ||
            upper.endsWith(".DSA") || upper.endsWith(".EC")
    }

    private fun serviceLines(bytes: ByteArray): List<String> =
        String(bytes, Charsets.UTF_8).lines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

    private fun isMultiRelease(z: ZipFile): Boolean {
        val m = z.getEntry(MANIFEST) ?: return false
        val attrs = java.util.jar.Manifest(z.getInputStream(m)).mainAttributes
        return attrs.getValue("Multi-Release")?.trim().equals("true", ignoreCase = true)
    }

    private fun hasEntry(jar: File, name: String): Boolean =
        java.util.zip.ZipFile(jar).use { it.getEntry(name) != null }

    /** 2000-01-01 00:00 in the zone the zip's local time is read in, as `mez build` stamps its jars. */
    private fun fixedTime(): Long = java.time.LocalDateTime.of(2000, 1, 1, 0, 0)
        .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return hex(md.digest())
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}
