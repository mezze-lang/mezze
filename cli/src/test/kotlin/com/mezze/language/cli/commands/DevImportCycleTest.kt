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
 * An import cycle is a diagnostic `mez dev` reports and survives, not an error
 * that ends the session.
 *
 * The resolver throws its own `ModuleError` for a cycle, before the module
 * loader converts it, and the dev compile caught only the loader's. In watch
 * mode the one save that closed a cycle escaped to the top-level handler and
 * ended `mez dev`, so the save that opened it again reloaded nothing. The
 * compile is the same one `--no-watch` runs, so that is where this looks: the
 * cycle must come back as `mez check` renders it, error[M0802], from the compile.
 */
class DevImportCycleTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    @Test
    fun `an import cycle is reported as a diagnostic by the dev compile`() {
        write("Mezze.toml", """
            [package]
            name = "cyc"
            version = "0.1.0"

            [[app]]
            name = "cyc"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/a.mz", """
            use b

            pub let ping = { n: Int } -> if n <= 0 then 1 else b::pong { n = n - 1 }
        """)
        write("src/b.mz", """
            use a

            pub let pong = { n: Int } -> if n <= 0 then 2 else a::ping { n = n - 1 }
        """)
        write("src/app.mz", """
            use std::effects::log::{ Console, println }
            use a

            let main = {} -> perform Console in println { msg = a::ping { n = 3 }.to_str {} }
        """)
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "dev", "--no-watch"))
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        assertTrue("error[M0802]" in output, "expected the cycle as a diagnostic, got:\n$output")
        assertEquals(4, process.exitValue(), "a program that does not compile exits 4:\n$output")
    }
}
