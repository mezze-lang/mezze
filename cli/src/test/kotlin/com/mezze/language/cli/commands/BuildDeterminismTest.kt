package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The same sources pack the same app, whether compiled fresh or read back from
 * the project store.
 *
 * The packed closure is the key a native build's up-to-date check compares, so a
 * difference here rebuilt `-O2` binaries for nothing — the first build after
 * every recompile. Two causes were found in the web smoke fixture, which this
 * builds: a derived codec impl whose `__codec_config` local took its identity
 * from whatever declaration the module ended with, and a user lambda sharing its
 * hash with an identical stdlib one, where the fresh compile carried its own copy
 * and the store held the other.
 */
class BuildDeterminismTest {

    @TempDir lateinit var dir: File

    private val home by lazy {
        File(dir, "home").also { h ->
            File(h, "lib").mkdirs()
            ZipOutputStream(File(h, "lib/mezze-runtime.jar").outputStream()).use { z ->
                z.putNextEntry(ZipEntry("placeholder.txt")); z.write("x".toByteArray()); z.closeEntry()
            }
        }
    }

    private fun fixture(): File {
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null && !File(d, "fixtures/native-server-smoke").isDirectory) d = d.parentFile
        return File(d ?: error("fixtures/native-server-smoke not found above ${System.getProperty("user.dir")}"),
            "fixtures/native-server-smoke")
    }

    private fun build(root: File): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val pb = ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "build"))
            .directory(root).redirectErrorStream(true)
        for (k in listOf("MEZZE_JAVA_OPTS", "MEZZE_STORE_DIR", "MEZZE_OUT_DIR", "MEZZE_DEPS_DIR", "MEZZE_CACHE_DIR")) pb.environment().remove(k)
        pb.environment()["MEZZE_HOME"] = home.path
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(5, TimeUnit.MINUTES), out)
        assertEquals(0, p.exitValue(), out)
        return out
    }

    private fun packed(root: File): ByteArray =
        ZipFile(File(root, ".build/server_smoke.jar")).use { z ->
            z.getInputStream(z.getEntry("META-INF/mezze/embedded-app.cbor")).readBytes()
        }

    @Test
    fun `a fresh compile and a cached build pack the same bytes`() {
        val root = File(dir, "smoke")
        fixture().copyRecursively(root)
        build(root)
        val fresh = packed(root)
        build(root)
        val cached = packed(root)
        assertArrayEquals(fresh, cached, "the first build after a compile packs what the cached build packs")
    }
}
