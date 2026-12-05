package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * A cold `mez check` says the same thing however many threads check the project's
 * modules: the same types, the same errors in the same order, the same
 * exit code — for a project that passes and for one with faults in modules that do
 * not import each other, which are checked at the same time.
 */
class ThreadCountCheckTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun cold(threads: Int, vararg args: String): Pair<Int, String> {
        project.resolve(".mez").toFile().deleteRecursively()
        return warm(threads, *args)
    }

    /** `mez check` over what the last check kept. */
    private fun warm(threads: Int, vararg args: String): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check") + args)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also {
                it.environment()["MEZZE_HOME"] = project.resolve(".home").toString()
                it.environment()["MEZZE_CHECK_THREADS"] = threads.toString()
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        // The time taken, and what the JVM says of itself, are no part of what the check says.
        return process.exitValue() to output.lines().filterNot { it.startsWith("WARNING: ") }.joinToString("\n").replace(Regex("""\([0-9.]+ms\)"""), "")
    }

    /** Layers of [width] modules, each importing two of the layer below; [broken] modules hold a type error. */
    private fun layered(layers: Int, width: Int, broken: Set<String>) {
        write("Mezze.toml", """
            [package]
            name = "layers"
            version = "0.1.0"

            [[app]]
            name = "layers"
            path = "src/app.mz"
            entry = "main"
        """)
        for (l in 0 until layers) for (w in 0 until width) {
            val name = "m${l}_$w"
            val below = if (l == 0) emptyList() else listOf("m${l - 1}_$w", "m${l - 1}_${(w + 1) % width}")
            val uses = below.joinToString("\n") { "use $it" }
            val sum = below.joinToString("") { " + $it::value { x = x }" }
            val fault = if (name in broken) "pub let wrong = { x: Int } -> x + \"$name\"\n" else ""
            project.resolve("src/$name.mz").also { it.parent.createDirectories() }.writeText(
                "$uses\npub let value = { x: Int } -> do\n  let unused_$name = x\n  x + $l$sum\n$fault",
            )
        }
        val top = (0 until width).map { "m${layers - 1}_$it" }
        write("src/app.mz", top.joinToString("\n") { "use $it" } + "\n\nlet total = { x: Int } -> " +
            top.joinToString(" + ") { "$it::value { x = x }" } + "\n\nlet main = {} -> {}\n")
    }

    @Test
    fun `a project that passes prints the same on one thread and on many`() {
        layered(layers = 4, width = 6, broken = emptySet())
        val (exit1, out1) = cold(1)
        assertEquals(0, exit1, out1)
        assertTrue("total : { x: Int } -> Int" in out1 && "Check passed" in out1, "the premise — the program's types are printed: $out1")
        for (threads in listOf(2, 8)) {
            val (exit, out) = cold(threads)
            assertEquals(out1, out, "on $threads threads")
            assertEquals(exit1, exit)
        }
    }

    @Test
    fun `a check after edits, over what a check on any number of threads kept, prints the same`() {
        layered(layers = 4, width = 6, broken = emptySet())
        fun editAndCheck(threads: Int, round: Int): Pair<Int, String> {
            // A body edited low in the graph (every identity above it moves, no interface does), then a signature.
            val low = project.resolve("src/m0_2.mz")
            low.writeText(low.toFile().readText().replace(Regex("x \\+ 0(\\+ [0-9]+)?"), "x + 0 + $round"))
            val a = warm(threads)
            val mid = project.resolve("src/m1_4.mz")
            mid.writeText(mid.toFile().readText().replace("pub let value = { x: Int }", "pub let value = { x: Int, extra: Int }")
                .replace(Regex("\\{ x = x }"), "{ x = x }"))
            return warm(threads).let { (exit, out) -> exit to a.second + "\n---\n" + out }
        }
        val (exit1, out1) = cold(1)
        assertEquals(0, exit1, out1)
        val after1 = editAndCheck(1, 1)
        for (threads in listOf(2, 8)) {
            layered(layers = 4, width = 6, broken = emptySet())
            assertEquals(out1, cold(threads).second, "cold on $threads threads")
            val after = editAndCheck(threads, 1)
            assertEquals(after1, after, "after the edits, on $threads threads (kept by a check on $threads)")
        }
    }

    @Test
    fun `faults in modules checked at the same time are reported the same on one thread and on many`() {
        layered(layers = 4, width = 6, broken = setOf("m1_0", "m1_3", "m1_5", "m2_2"))
        val (exit1, out1) = cold(1)
        assertTrue(exit1 != 0 && "m1_0" in out1, "the premise — the faults are reported: $out1")
        for (threads in listOf(2, 8)) repeat(2) {
            val (exit, out) = cold(threads)
            assertEquals(out1, out, "on $threads threads")
            assertEquals(exit1, exit)
        }
        val (jsonExit1, json1) = cold(1, "--json")
        val (jsonExit8, json8) = cold(8, "--json")
        assertEquals(json1, json8, "the JSON diagnostics on 8 threads")
        assertEquals(jsonExit1, jsonExit8)
    }
}
