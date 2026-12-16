package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * `mez check` of `"sum: $(1 + 2)"`: the interpolation needs a Str and `1 + 2` is an Int, which `NumAdd`'s `'out` says only
 * once its impl is chosen. It is worded as the interpolation — as `"$(5)"` is — with the interpolation's hint and the caret
 * under `1 + 2`; it was "Type mismatch for associated type 'out': expected Int but got Str" with no hint.
 */
class InterpolationFaultCheckTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `an operator inside an interpolation is worded as the interpolation, through mez check`() {
        dir.resolve("main.mz").writeText("let s = \"sum: \$(1 + 2)\"\n")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check", "main.mz"))
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = dir.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "mez did not finish")
        assertTrue(process.exitValue() != 0, output)
        assertTrue(output.contains("error[T0201]: String interpolation requires String type, but expression has type Int"), output)
        assertTrue(output.contains("main.mz:1:17"), output)
        assertTrue(output.contains("= hint: interpolated expressions must produce a `Str` — use `.to_dbg {}` (available on any type), or `.to_str {}` on a scalar"), output)
        assertFalse(output.contains("associated type"), output)
    }
}
