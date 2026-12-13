package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A built jar starts in a small heap, and a heap too small to start in is
 * reported as a Mezze error, not a JVM stack trace.
 *
 * The jar is a copy of the runtime jar, so it carries the whole stdlib snapshot
 * (~50 MB of CBOR). Start-up used to decode all of it — for functions the app's
 * embedded closure already holds — and `jvm = ["-Xmx77m"]` died with an
 * OutOfMemoryError inside that decode, as a raw trace.
 *
 * (Below ~4 MiB the JVM's own launcher cannot open the jar, before any Mezze
 * code runs; that floor is not ours to report.)
 *
 * Built by `mez` (a separate process) against the real runtime jar, and run
 * through the launcher `mez build` writes, with the heap set the way a user
 * sets it: MEZZE_JAVA_OPTS.
 */
class JarHeapFloorTest {

    @TempDir lateinit var dir: File

    private lateinit var launcher: File

    private val home by lazy {
        File(dir, "home").also { h ->
            val runtime = File(System.getProperty("mezze.test.runtimeJar") ?: error("mezze.test.runtimeJar not set"))
            check(runtime.isFile) { "no runtime jar at $runtime" }
            File(h, "lib").mkdirs()
            runtime.copyTo(File(h, "lib/mezze-runtime.jar"))
        }
    }

    private val java = File(System.getProperty("java.home"), "bin/java").path

    private data class Run(val code: Int, val out: String, val err: String)

    private fun run(cmd: List<String>, cwd: File, env: Map<String, String>): Run {
        val pb = ProcessBuilder(cmd).directory(cwd)
        for (k in listOf("MEZZE_JAVA_OPTS", "MEZZE_NATIVE_OPTS", "MEZZE_NATIVE_BUILD", "MEZZE_ENGINE_OPTS", "MEZZE_STORE_DIR",
                "MEZZE_OUT_DIR", "MEZZE_DEPS_DIR", "MEZZE_CACHE_DIR")) pb.environment().remove(k)
        pb.environment()["MEZZE_HOME"] = home.path
        pb.environment().putAll(env)
        val errFile = File(dir, "err-${System.nanoTime()}.txt")
        val p = pb.redirectError(errFile).start()
        val out = com.mezze.testing.ChildOutput.within(p, 5, TimeUnit.MINUTES, "${cmd.joinToString(" ")} did not finish")
        return Run(p.exitValue(), out, errFile.readText())
    }

    @BeforeEach
    fun build() {
        val root = File(dir, "proj").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/app.mz").writeText(
            "use std::effects::log::{println, Console}\n\nlet main = {} -> perform Console in println { msg = \"small-heap-ok\" }\n")
        File(root, "Mezze.toml").writeText(
            "[package]\nname = \"demo\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"demo\"\npath = \"src/app.mz\"\nentry = \"main\"\n")
        val r = run(listOf(java, "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "build"), root, emptyMap())
        assertEquals(0, r.code, r.out + r.err)
        launcher = File(root, ".build/demo")
        assertTrue(launcher.canExecute(), r.out)
    }

    // MEZZE_SHOW_JVM_WARNINGS: the launcher's incubator-notice filter is a background
    // `grep` that can still be writing stderr after the JVM has exited; with it off,
    // stderr is the JVM's own and complete when the process ends.
    private fun launch(heap: String) =
        run(listOf(launcher.path), launcher.parentFile,
            mapOf("MEZZE_JAVA" to java, "MEZZE_JAVA_OPTS" to "-Xmx$heap", "MEZZE_SHOW_JVM_WARNINGS" to "1"))

    @Test
    fun `the jar starts in a 16 MiB heap`() {
        val r = launch("16m")
        assertEquals(0, r.code, r.out + r.err)
        assertEquals("small-heap-ok", r.out.trim(), r.err)
    }

    @Test
    fun `a heap too small to start in is a one-line Mezze error`() {
        val r = launch("6m")
        assertNotEquals(0, r.code, r.out + r.err)
        assertTrue(r.err.contains("out of memory") && r.err.contains("-Xmx"), r.err)
        // Refused up front, every time: a start at this size used to race the JVM's own start-up
        // (a hang, a crash file and core dump, or a raw trace, some runs in a hundred).
        assertTrue(r.err.contains("needs at least 7 MiB to start"), r.err)
        assertFalse(File(launcher.parentFile, "core").exists() || launcher.parentFile.list()!!.any { it.startsWith("hs_err") },
            "no JVM crash file")
        assertFalse(r.err.contains("Exception in thread") || r.err.contains("\tat "), "no stack trace:\n${r.err}")
    }
}
