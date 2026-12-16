package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * `mez check` of an operator's result where another type is asked: `1 + 2` is an Int, which `NumAdd`'s `'out` says only
 * once its impl is chosen. It is worded as the place it goes — an interpolation as `"$(5)"` is, an annotation as
 * `let x: Str = 3` is — with that place's hint and the caret under `1 + 2`; it was "Type mismatch for associated type
 * 'out': expected Int but got Str" with no hint.
 */
class OperatorResultFaultCheckTest {

    @TempDir
    lateinit var dir: Path

    private fun check(source: String): String {
        dir.resolve("main.mz").writeText(source)
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check", "main.mz"))
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = dir.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "mez did not finish")
        assertTrue(process.exitValue() != 0, output)
        return output
    }

    /** `let x: Str = 1 + 2`: the annotation's mismatch, as `let x: Str = 3` is — it was "Type mismatch for associated type 'out'". */
    @Test
    fun `an operator's result against an annotation is the annotation's mismatch, through mez check`() {
        val output = check("let x: Str = 1 + 2\n")
        assertTrue(output.contains("error[T0210]: Type annotation mismatch for 'x': declared as Str but expression has type Int"), output)
        assertTrue(output.contains("main.mz:1:14"), output)
        assertTrue(output.contains("= hint: either change the annotation to match the body, or change the body to produce the annotated type"), output)
        assertFalse(output.contains("associated type"), output)
    }

    @Test
    fun `an operator inside an interpolation is worded as the interpolation, through mez check`() {
        val output = check("let s = \"sum: \$(1 + 2)\"\n")
        assertTrue(output.contains("error[T0201]: String interpolation requires String type, but expression has type Int"), output)
        assertTrue(output.contains("main.mz:1:17"), output)
        assertTrue(output.contains("= hint: interpolated expressions must produce a `Str` — use `.to_dbg {}` (available on any type), or `.to_str {}` on a scalar"), output)
        assertFalse(output.contains("associated type"), output)
    }
}
