package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * A built app's start does only what its first output needs — measured in
 * WORK, not milliseconds, so the guard holds on a loaded machine.
 *
 * The app has a module of 60 functions its `main` never calls. Started with
 * `MEZZE_STARTUP_STATS=1`, the runtime reports what it did before the program
 * ended (EmbeddedExec): how many functions it decoded, how many native groups
 * and DSL declaration files it loaded, whether it read the stdlib snapshot, and
 * how many classes the JVM loaded. Each bound is what the start needs today
 * with a margin; a change that makes the start do the program's or the
 * stdlib's work again (decode every function, read the snapshot, register every
 * native) fails here.
 */
class StartupWorkGuardTest {

    @TempDir
    lateinit var project: Path

    private fun java() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    private fun run(cmd: List<String>, env: Map<String, String> = emptyMap()): Pair<Int, String> {
        val process = ProcessBuilder(cmd)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString(); it.environment().putAll(env) }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "did not finish: $cmd" }
        return process.exitValue() to output
    }

    @Test
    fun `a built app's start decodes, registers and loads only what it runs`() {
        val rt = project.resolve(".home/lib/mezze-runtime.jar").also { it.parent.createDirectories() }
        java.util.zip.ZipOutputStream(Files.newOutputStream(rt)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt")); z.write("runtime".toByteArray()); z.closeEntry()
        }
        project.resolve("Mezze.toml").writeText("""
            [package]
            name = "guard"
            version = "0.1.0"

            [[app]]
            name = "guard"
            path = "src/app.mz"
            entry = "main"
        """.trimIndent() + "\n")
        project.resolve("src").createDirectories()
        // A library module the app calls one function of — the shape of a real program
        // (the entry module's own top-level lets are all bound at the start).
        val unused = (0 until 60).joinToString("\n") { i -> "pub let unused_$i = { n: Int } -> n * $i + ${i + 1}" }
        project.resolve("src/lib.mz").writeText(unused + "\n\npub let greet = { n: Int } -> n * 6 + 1000000\n")
        project.resolve("src/app.mz").writeText("""
            use std::effects::log::{ Console, println }
            use lib

            pub let main = {} -> perform Console in println { msg = (lib::greet { n = 7 }).to_str {} }
        """.trimIndent() + "\n")
        val cp = System.getProperty("java.class.path")
        val (rc, out) = run(listOf(java(), "-cp", cp, "com.mezze.language.cli.MainKt", "build"))
        assertEquals(0, rc, out)

        val jar = project.resolve(".build/guard.jar").toFile()
        val (appRc, appOut) = run(
            listOf(java(), "-cp", jar.path + java.io.File.pathSeparator + cp, "com.mezze.interpreter.standalone.MezzeAppMain"),
            mapOf("MEZZE_STARTUP_STATS" to "1"),
        )
        assertEquals(0, appRc, appOut)
        assertTrue("1000042" in appOut, "the app did not run:\n$appOut")
        val stats = Regex("""startup-stats (.*)""").find(appOut)?.groupValues?.get(1)
            ?: error("no startup-stats line:\n$appOut")
        val n = stats.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        val functions = n.getValue("functions").toInt()
        val decoded = n.getValue("decoded").toInt()
        assertTrue(functions >= 60, "the program lost its unused functions: $stats")
        // main, greet, the entry wrapper, Console's performer and ops — not the 60 it never calls.
        assertTrue(decoded <= 12, "decoded $decoded of $functions functions to run main: $stats")
        assertEquals("0", n.getValue("stdlibSections"), "the start read the stdlib snapshot: $stats")
        assertTrue(n.getValue("nativeGroups").toInt() <= 4, "registered native groups it does not call: $stats")
        assertTrue(n.getValue("dslFiles").toInt() <= 3, "loaded DSL declaration files it does not call: $stats")
        assertTrue(n.getValue("classes").toInt() <= CLASS_BUDGET, "loaded ${n["classes"]} classes (budget $CLASS_BUDGET): $stats")
    }

    companion object {
        /**
         * Classes loaded by the end of this app on the test's class path (3,982 on
         * 2026-12-10, counted after the stats' own JMX loads), with a margin. Before
         * natives and DSL declarations loaded lazily it was ~1,800 more.
         */
        const val CLASS_BUDGET = 4400
    }
}
