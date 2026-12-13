package com.mezze.language.cli.`package`

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The GraalPy `mez sync` runs a provider's `pip install` with is a FILE that
 * `sys.executable` names.
 *
 * It was `java -cp <runtime>:<25 jars> GraalPythonMain` spliced into the
 * template, so inside GraalPy `sys.executable` was that whole command line
 * (plus JVM flags) and `os.path.exists(sys.executable)` was False. Everything
 * that runs `sys.executable` broke: Meson (numpy builds from source through it),
 * and every console script pip writes — its shebang `#!<java -XX… -classpath …>`
 * is "No such file or directory".
 *
 * Runs the real GraalPy 25.0.3 over the merged jar; skipped where those jars
 * were never fetched (see [GraalPyJars]).
 */
class JarSetGraalPyTest {

    @TempDir lateinit var tmp: Path

    private fun bundle(): JarSet.Bundle {
        val jars = GraalPyJars.assumeAvailable()
        return assertNotNull(JarSet.ensure(GraalPyJars.entries(jars), GraalPyJars.runtimeJar!!, listOf(GraalPyJars.LAUNCHER), GraalPyJars.java, sharedStore))
    }

    private fun run(cmd: List<String>, env: Map<String, String> = emptyMap()): Pair<Int, String> {
        val p = ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true)
            .also { it.environment().putAll(env) }.start()
        p.outputStream.close()
        val out = com.mezze.testing.ChildOutput.within(p, 5, TimeUnit.MINUTES, "did not finish: $cmd")
        return p.exitValue() to out
    }

    @Test
    fun `sys executable is the launcher, which exists and runs`() {
        val b = bundle()
        val python = b.launchers.getValue("graalpy")
        val (rc, out) = run(listOf(python.absolutePath, "-c", """
            import os, subprocess, sys
            print("exe=" + sys.executable)
            print("exists=" + str(os.path.exists(sys.executable)))
            print("child=" + subprocess.run([sys.executable, "-c", "print(6 * 7)"], capture_output=True, text=True).stdout.strip())
        """.trimIndent()))
        assertEquals(0, rc, out)
        val lines = out.lines()
        assertTrue("exe=${python.absolutePath}" in lines, out)
        assertTrue("exists=True" in lines, out)
        assertTrue("child=42" in lines, out)
    }

    /** A wheel with one console script, so pip installs it with no network. */
    private fun wheel(): File {
        val files = linkedMapOf(
            "hello_mz/__init__.py" to "def main():\n    print('hello from a console script')\n",
            "hello_mz-1.0.dist-info/METADATA" to "Metadata-Version: 2.1\nName: hello-mz\nVersion: 1.0\n",
            "hello_mz-1.0.dist-info/WHEEL" to "Wheel-Version: 1.0\nGenerator: mez-test\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
            "hello_mz-1.0.dist-info/entry_points.txt" to "[console_scripts]\nhello-mz = hello_mz:main\n",
        )
        val record = buildString {
            for ((n, body) in files) {
                val digest = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(body.toByteArray()))
                append("$n,sha256=$digest,${body.toByteArray().size}\n")
            }
            append("hello_mz-1.0.dist-info/RECORD,,\n")
        }
        files["hello_mz-1.0.dist-info/RECORD"] = record
        val whl = tmp.resolve("hello_mz-1.0-py3-none-any.whl").toFile()
        ZipOutputStream(whl.outputStream()).use { z ->
            for ((n, body) in files) { z.putNextEntry(ZipEntry(n)); z.write(body.toByteArray()); z.closeEntry() }
        }
        return whl
    }

    @Test
    fun `a console script pip installs runs`() {
        val b = bundle()
        val target = tmp.resolve("site").toFile()
        val (rc, out) = run(listOf(b.launchers.getValue("graalpy").absolutePath, "-m", "pip", "install", "--no-index", "--no-deps",
            "--disable-pip-version-check", "--target", target.absolutePath, wheel().absolutePath))
        assertEquals(0, rc, out)
        val script = File(target, "bin/hello-mz")
        assertTrue(script.isFile, out)
        assertEquals("#!${b.launchers.getValue("graalpy").absolutePath}", script.readLines().first(), "pip's shebang is sys.executable")
        val (rc2, out2) = run(listOf(script.absolutePath), mapOf("PYTHONPATH" to target.absolutePath))
        assertEquals(0, rc2, out2)
        assertTrue(out2.lines().contains("hello from a console script"), out2)
    }

    @Test
    fun `the merged jar holds no class the runtime jar has, and no signature`() {
        val b = bundle()
        val runtime = ZipFile(GraalPyJars.runtimeJar!!).use { z -> z.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toSet() }
        val merged = ZipFile(b.jar).use { z -> z.entries().asSequence().map { it.name }.toList() }
        val both = merged.filter { it in runtime }
        assertTrue(both.isEmpty(), "${both.size} classes are in both, e.g. ${both.take(5)}")
        assertTrue(merged.none { it.matches(Regex("META-INF/[^/]+\\.(SF|RSA|DSA|EC)")) }, "signature files left in")
        // The python provider's truffle-api and polyglot are what the runtime bundles: all left out.
        assertTrue(merged.none { it.startsWith("com/oracle/truffle/api/") || it.startsWith("org/graalvm/polyglot/") })
        assertTrue("com/oracle/graal/python/shell/GraalPythonMain.class" in merged)
        assertTrue(merged.toSet().size == merged.size, "an entry is in twice")
    }

    @Test
    fun `the same jars merge to the same bytes`() {
        val jars = GraalPyJars.assumeAvailable()
        val a = tmp.resolve("a.jar").toFile()
        val b = tmp.resolve("b.jar").toFile()
        JarSet.merge(jars, GraalPyJars.runtimeJar!!, a)
        JarSet.merge(jars, GraalPyJars.runtimeJar!!, b)
        assertTrue(a.length() > 0 && java.nio.file.Files.mismatch(a.toPath(), b.toPath()) == -1L, "two merges differ")
    }

    companion object {
        /** One store for the class: the merge (~150 MB of jars) is made once. */
        @JvmStatic @TempDir lateinit var sharedStoreDir: Path
        val sharedStore: File get() = sharedStoreDir.toFile()
    }
}
