package com.mezze.language.cli.`package`

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The merged dependency jar ([JarSet]): one jar for every resolved jar, minus
 * what the runtime jar already has, minus signatures, with service files joined,
 * and the same bytes for the same inputs.
 *
 * The python provider brings ~25 jars, among them truffle-api and polyglot (which
 * the runtime jar bundles) and bouncycastle's SIGNED jars; `mez sync`, `mez dev`
 * and `mez build` each assembled that list on their own, and sync's GraalPy was
 * a whole `java -cp …` command line that `sys.executable` could not run.
 */
class JarSetTest {

    @TempDir lateinit var tmp: Path

    private fun jar(name: String, entries: Map<String, String>, manifest: String? = null, time: Long = 0L): File {
        val f = tmp.resolve(name).toFile()
        f.parentFile.mkdirs()
        ZipOutputStream(f.outputStream()).use { z ->
            if (manifest != null) {
                z.putNextEntry(ZipEntry("META-INF/MANIFEST.MF").apply { this.time = time + 1000 }); z.write(manifest.toByteArray()); z.closeEntry()
            }
            for ((n, body) in entries) {
                z.putNextEntry(ZipEntry(n).apply { this.time = time + 5000 }); z.write(body.toByteArray()); z.closeEntry()
            }
        }
        return f
    }

    private fun entries(f: File): Map<String, String> = ZipFile(f).use { z ->
        z.entries().asSequence().filterNot { it.isDirectory }.associate { it.name to z.getInputStream(it).readBytes().decodeToString() }
    }

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private val runtimeEntries = mapOf(
        "com/oracle/truffle/api/Node.class" to "runtime-truffle",
        "org/graalvm/polyglot/Context.class" to "runtime-polyglot",
        "META-INF/services/com.oracle.truffle.api.provider.TruffleLanguageProvider" to "com.mezze.Provider\n",
        "META-INF/LICENSE" to "runtime license",
    )

    /** A runtime jar, a bouncycastle-like signed MR jar, a python-like jar bundling truffle, and a non-MR jar. */
    private fun inputs(time: Long = 0L): Pair<File, List<File>> {
        val runtime = jar("runtime-$time/mezze-runtime.jar", runtimeEntries, "Manifest-Version: 1.0\nMulti-Release: true\n\n", time)
        val signed = jar("in-$time/bcprov.jar", mapOf(
            "META-INF/BC1024KE.SF" to "Signature-Version: 1.0\n",
            "META-INF/BC1024KE.DSA" to "sig",
            "META-INF/SIG-ROOT" to "sig",
            "module-info.class" to "bc module",
            "META-INF/versions/9/module-info.class" to "bc module 9",
            "org/bouncycastle/Prov.class" to "bc-base",
            "META-INF/versions/11/org/bouncycastle/Prov.class" to "bc-11",
            "META-INF/services/java.security.Provider" to "org.bouncycastle.Prov\n",
        ), "Manifest-Version: 1.0\nMulti-Release: true\nName: org/bouncycastle/Prov.class\nSHA-256-Digest: abc=\n\n", time)
        val python = jar("in-$time/python-language.jar", mapOf(
            "com/oracle/truffle/api/Node.class" to "guest-truffle",           // the runtime has it
            "com/oracle/graal/python/PythonLanguage.class" to "py",
            "com/oracle/graal/python/shell/GraalPythonMain.class" to "main",
            "org/bouncycastle/Prov.class" to "a second copy",                  // bcprov is earlier: it wins
            "META-INF/services/com.oracle.truffle.api.provider.TruffleLanguageProvider" to
                "# comment\ncom.mezze.Provider\ncom.oracle.graal.python.Provider\n",
            "META-INF/LICENSE" to "python license",
            "META-INF/INDEX.LIST" to "index",
            // Not a Multi-Release jar: this overlay was inert and must stay so.
            "META-INF/versions/17/com/oracle/graal/python/PythonLanguage.class" to "inert",
        ), "Manifest-Version: 1.0\n\n", time)
        val regex = jar("in-$time/regex.jar", mapOf(
            "com/oracle/truffle/regex/Regex.class" to "regex",
            "META-INF/services/com.oracle.truffle.api.provider.TruffleLanguageProvider" to "com.oracle.truffle.regex.Provider\n",
        ), null, time)
        return runtime to listOf(signed, python, regex)
    }

    @Test
    fun `nothing the runtime jar has is in the merged jar, and the first jar's copy wins`() {
        val (runtime, ins) = inputs()
        val out = tmp.resolve("deps.jar").toFile()
        JarSet.merge(ins, runtime, out)
        val got = entries(out)
        for (name in runtimeEntries.keys.filterNot { it.startsWith("META-INF/services/") }) {
            assertFalse(name in got, "$name is the runtime jar's, and stays out")
        }
        assertEquals("py", got["com/oracle/graal/python/PythonLanguage.class"])
        assertEquals("bc-base", got["org/bouncycastle/Prov.class"], "the earlier jar on the classpath wins")
        assertEquals("regex", got["com/oracle/truffle/regex/Regex.class"])
    }

    @Test
    fun `signatures, module descriptors and the index are dropped`() {
        val (runtime, ins) = inputs()
        val out = tmp.resolve("deps.jar").toFile()
        val stats = JarSet.merge(ins, runtime, out)
        val names = entries(out).keys
        assertTrue(names.none { it.endsWith(".SF") || it.endsWith(".DSA") || it.endsWith(".RSA") || it.endsWith(".EC") || it.startsWith("META-INF/SIG-") }, "$names")
        assertTrue(names.none { it.endsWith("module-info.class") }, "$names")
        assertFalse("META-INF/INDEX.LIST" in names)
        assertEquals(3, stats.signatures)
        // The fresh manifest carries no per-entry digests of the signed jar.
        val mf = entries(out).getValue("META-INF/MANIFEST.MF")
        assertFalse(mf.contains("Digest"), mf)
        // And the JDK opens it as a verified jar.
        java.util.jar.JarFile(out, true).use { j ->
            for (e in j.entries()) j.getInputStream(e).use { it.readBytes() }
            assertNull(j.getJarEntry("org/bouncycastle/Prov.class").codeSigners)
        }
    }

    @Test
    fun `service files are joined, without what the runtime jar already lists`() {
        val (runtime, ins) = inputs()
        val out = tmp.resolve("deps.jar").toFile()
        JarSet.merge(ins, runtime, out)
        val got = entries(out)
        assertEquals(
            "com.oracle.graal.python.Provider\ncom.oracle.truffle.regex.Provider\n",
            got["META-INF/services/com.oracle.truffle.api.provider.TruffleLanguageProvider"],
        )
        assertEquals("org.bouncycastle.Prov\n", got["META-INF/services/java.security.Provider"])
    }

    @Test
    fun `versioned entries stay only from a Multi-Release jar`() {
        val (runtime, ins) = inputs()
        val out = tmp.resolve("deps.jar").toFile()
        JarSet.merge(ins, runtime, out)
        val got = entries(out)
        assertEquals("bc-11", got["META-INF/versions/11/org/bouncycastle/Prov.class"])
        assertFalse("META-INF/versions/17/com/oracle/graal/python/PythonLanguage.class" in got)
        java.util.jar.JarFile(out).use { assertTrue(it.isMultiRelease) }
    }

    @Test
    fun `the same inputs give the same bytes, whenever their entries were stamped`() {
        val (runtimeA, insA) = inputs(time = 0L)
        val (runtimeB, insB) = inputs(time = 400_000_000_000L)
        assertFalse(sha(insA[0]) == sha(insB[0]), "the inputs differ in their entry times")
        val a = tmp.resolve("a.jar").toFile()
        val b = tmp.resolve("b.jar").toFile()
        JarSet.merge(insA, runtimeA, a)
        JarSet.merge(insB, runtimeB, b)
        assertContentEquals(a.readBytes(), b.readBytes())
        // Sorted, the manifest first.
        val names = ZipFile(a).use { z -> z.entries().asSequence().map { it.name }.toList() }
        assertEquals(listOf("META-INF/", "META-INF/MANIFEST.MF"), names.take(2))
        assertEquals(names.drop(2).sorted(), names.drop(2))
    }

    private fun entry(f: File) = ResolvedJarsClasspath.JarEntry(f.name, f.name, sha(f), f)

    @Test
    fun `ensure keys the bundle on the runtime and the jars, writes it once, and the launchers a provider declares`() {
        val (runtime, ins) = inputs()
        val store = tmp.resolve("store").toFile()
        val java = tmp.resolve("jdk/bin/java").toFile().apply { parentFile.mkdirs(); writeText("") }
        val launcher = JarSet.Launcher("guest", "com.oracle.graal.python.shell.GraalPythonMain", "--exe={self}")

        val dev = JarSet.ensure(ins.map(::entry), runtime, listOf(launcher), java = null, store = store)
        assertNotNull(dev)
        assertEquals(File(JarSet.root(store), dev.dir.name), dev.dir)
        assertEquals(JarSet.JAR_NAME, dev.jar.name)
        assertTrue(dev.launchers.isEmpty(), "without a java (mez dev / build) no launcher is written")
        val stamp = dev.jar.lastModified()
        dev.jar.setLastModified(stamp - 100_000)

        val sync = JarSet.ensure(ins.map(::entry), runtime, listOf(launcher), java = java, store = store)!!
        assertEquals(dev.jar, sync.jar)
        assertEquals(stamp - 100_000, sync.jar.lastModified(), "an existing bundle is not rewritten")
        val sh = assertNotNull(sync.launchers["guest"])
        assertEquals(File(sync.dir, "bin/guest"), sh)
        assertTrue(sh.canExecute())
        val text = sh.readText()
        assertTrue(text.contains("'--exe=${sh.absolutePath}'"), "the provider's self argument, with {self} = the launcher: $text")
        assertTrue(text.contains("-cp '${runtime.absolutePath}:${sync.jar.absolutePath}' ${launcher.main}"), text)
        assertTrue(text.startsWith("#!/bin/sh\n") && text.contains("exec '${java.absolutePath}'"), text)
        assertTrue(File(sync.dir, "bin/guest.bat").readText().contains("\"--exe=${File(sync.dir, "bin/guest.bat").absolutePath}\""))

        // A launcher with no `self` gets no extra argument.
        val bare = JarSet.ensure(ins.map(::entry), runtime, listOf(JarSet.Launcher("bare", launcher.main)), java = java, store = store)!!
        assertTrue(bare.launchers.getValue("bare").readText().contains("${launcher.main} \"\$@\""))

        // A main class in no jar is an error at sync, not a launcher that fails when run.
        val missing = runCatching {
            JarSet.ensure(ins.map(::entry), runtime, listOf(JarSet.Launcher("x", "no.such.Main")), java = java, store = store)
        }.exceptionOrNull()
        assertTrue(missing?.message?.contains("no.such.Main") == true, "$missing")

        // Another order is another classpath (another winner): another bundle.
        val reordered = JarSet.ensure(ins.reversed().map(::entry), runtime, store = store)!!
        assertFalse(reordered.dir == dev.dir)
        // No launchers asked for: none written, even with a java.
        val none = JarSet.ensure(listOf(entry(ins[2])), runtime, java = java, store = store)!!
        assertTrue(none.launchers.isEmpty())
        assertFalse(File(none.dir, "bin").exists())
        assertNull(JarSet.ensure(emptyList(), runtime, java = java, store = store))
    }
}
