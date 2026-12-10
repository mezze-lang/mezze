package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * `mez check` of a file whose function writes `with Ord 'a` and compares with `>` (the website's
 * functions page). Through the command, the stdlib's Ord reaches the checker as two copies of one
 * declaration — the registry's and the one `>`'s import resolves to — and the written constraint
 * must be the same ability as the comparison's: not T0210 "the body needs `with Ord`, which the
 * annotation does not declare" with `with Ord 'a, Ord 'a` inferred. (In-process the two copies are
 * one object, which is why WrittenConstraintAndGroupTest alone does not see it.)
 */
class WrittenConstraintCheckTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `a written with Ord is the Ord the body's comparison needs, through mez check`() {
        dir.resolve("main.mz").writeText("let larger : { a: 'a, b: 'a } with Ord 'a -> 'a = { a, b } -> if a > b then a else b\n")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check", "main.mz"))
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = dir.resolve(".home").toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        assertEquals(0, process.exitValue(), output)
    }
}
