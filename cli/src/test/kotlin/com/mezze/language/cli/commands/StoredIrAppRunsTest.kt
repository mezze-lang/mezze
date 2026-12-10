package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * A built app's IR entry is STORED (no deflate at build, no inflate at start),
 * and the app runs from it: [com.mezze.interpreter.standalone.EmbeddedAppLoader]
 * reads the entry straight into an array of its size, decodes it and runs the
 * entry. The runtime here is the test's classpath behind the built jar (whose
 * runtime part is a stand-in), so the jar's IR and descriptor are what is found.
 */
class StoredIrAppRunsTest {

    @TempDir
    lateinit var project: Path

    private fun java() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    private fun run(cmd: List<String>): Pair<Int, String> {
        val process = ProcessBuilder(cmd)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "did not finish: $cmd" }
        return process.exitValue() to output
    }

    @Test
    fun `the IR entry is stored and the app runs from it`() {
        val rt = project.resolve(".home/lib/mezze-runtime.jar").also { it.parent.createDirectories() }
        java.util.zip.ZipOutputStream(Files.newOutputStream(rt)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt")); z.write("runtime".toByteArray()); z.closeEntry()
        }
        project.resolve("Mezze.toml").writeText("""
            [package]
            name = "stored"
            version = "0.1.0"

            [[app]]
            name = "stored"
            path = "src/app.mz"
            entry = "main"
        """.trimIndent() + "\n")
        project.resolve("src").createDirectories()
        project.resolve("src/app.mz").writeText("""
            use std::effects::log::{ Console, println }

            let greet = { n: Int } -> n * 6 + 1000000
            pub let main = {} -> perform Console in println { msg = (greet { n = 7 }).to_str {} }
        """.trimIndent() + "\n")
        val cp = System.getProperty("java.class.path")
        val (rc, out) = run(listOf(java(), "-cp", cp, "com.mezze.language.cli.MainKt", "build"))
        assertEquals(0, rc, out)

        val jar = project.resolve(".build/stored.jar").toFile()
        ZipFile(jar).use { z ->
            val e = z.getEntry("META-INF/mezze/embedded-app.cbor")
            assertEquals(java.util.zip.ZipEntry.STORED, e.method, "the IR entry is not stored")
            val b = z.getInputStream(e).readBytes()
            assertEquals(java.util.zip.CRC32().apply { update(b) }.value, e.crc)
        }

        val (appRc, appOut) = run(listOf(java(), "-cp", jar.path + java.io.File.pathSeparator + cp, "com.mezze.interpreter.standalone.MezzeAppMain"))
        assertEquals(0, appRc, appOut)
        assertTrue("1000042" in appOut, "the app did not run from its stored IR:\n$appOut")
    }
}
