package com.mezze.language.codebase

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * A process opening a store loads the driver's library from the copy kept for the user, written once: it does
 * not write one of its own into the temporary directory (nor look through it, nor ask the OS what it is), which
 * cost the native `mez check` 124 of its 145 ms. Each run is a fresh JVM: the driver loads its library once
 * per process.
 */
class SqliteNativeLibraryTest {

    @TempDir
    lateinit var dir: Path

    private fun openStoreInNewJvm(tmp: File, cache: File): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            java, "-Djava.io.tmpdir=${tmp.absolutePath}", "-cp", System.getProperty("java.class.path"),
            OpenStoreMain::class.java.name, dir.resolve("project").toString(),
        )
            .redirectErrorStream(true)
            .also { it.environment()["XDG_CACHE_HOME"] = cache.absolutePath }
            .start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor(2, TimeUnit.MINUTES)) { "the JVM did not finish" }
        return process.exitValue() to out
    }

    @Test
    fun `the driver's library is kept once per user, not written to the temporary directory by each process`() {
        val tmp = dir.resolve("tmp").toFile().also { it.mkdirs() }
        val cache = dir.resolve("cache").toFile()
        repeat(2) {
            val (code, out) = openStoreInNewJvm(tmp, cache)
            assertEquals(0, code, out)
            assertTrue(out.lines().any { it.startsWith("lib.path=") && it.contains(cache.absolutePath) }, out)
        }
        assertEquals(emptyList<String>(), tmp.list()!!.filter { it.startsWith("sqlite-") }, "nothing written to the temporary directory")
        val kept = cache.walkTopDown().filter { it.isFile && it.name.contains("sqlitejdbc") }.toList()
        assertEquals(1, kept.size, "one copy, kept: $kept")
    }

    @Test
    fun `a kept copy that is not the driver's library is written again`() {
        val tmp = dir.resolve("tmp").toFile().also { it.mkdirs() }
        val cache = dir.resolve("cache").toFile()
        assertEquals(0, openStoreInNewJvm(tmp, cache).first)
        val kept = cache.walkTopDown().single { it.isFile && it.name.contains("sqlitejdbc") }
        val size = kept.length()
        kept.writeBytes(ByteArray(size.toInt()))   // same size, other content
        val (code, out) = openStoreInNewJvm(tmp, cache)
        assertEquals(0, code, out)
        assertTrue(kept.readBytes().any { it != 0.toByte() }, "the copy was written again")
    }
}

/** Opens (creating) a project store at the path given, and says where the driver's library was looked for. */
object OpenStoreMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val root = File(args[0]).also { it.mkdirs() }
        SQLiteMezzeStore.openProject(root, parseCache = false).close()
        println("lib.path=" + System.getProperty("org.sqlite.lib.path"))
    }
}
