package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A `mez check` after an earlier one — reading back the modules that one kept —
 * says exactly what a cold check of the same sources says.
 *
 * A kept module is keyed by its identity, which covers what its declarations
 * reference. An import broken in a declaration it never names leaves it
 * unchanged; the warm check read it back and never checked the broken import,
 * and printed "Check passed" where a cold one printed the import's errors.
 */
class WarmCheckTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun mez(threads: Int, vararg args: String): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also {
                it.environment()["MEZZE_HOME"] = project.resolve(".home").toString()
                it.environment()["MEZZE_CHECK_THREADS"] = threads.toString()
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        return process.exitValue() to output
    }

    /** The output with the time taken left out. */
    private fun body(output: String) = output.replace(Regex("""\([0-9.]+ms\)"""), "")

    /** A check with nothing kept: `.mez` moved aside for it, and put back. */
    private fun cold(threads: Int): Pair<Int, String> {
        val store = project.resolve(".mez").toFile()
        val aside = project.resolve(".mez-aside").toFile()
        check(store.renameTo(aside))
        try {
            return mez(threads, "check")
        } finally {
            project.resolve(".mez").toFile().deleteRecursively()
            check(aside.renameTo(store))
        }
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a warm check after an import breaks says what a cold check says`(threads: Int) {
        write("Mezze.toml", """
            [package]
            name = "warm"
            version = "0.1.0"

            [[app]]
            name = "warm"
            path = "src/app.mz"
            entry = "main"
        """)
        // app -> upper -> midl -> low. `upper` names only `midl::keep`; `midl::breaks`
        // is the one declaration that uses `low::bent`.
        write("src/low.mz", """
            pub let used = { x: Int } -> x + 1
            pub let bent = { a: Int, b: Int } -> a + b
        """)
        write("src/midl.mz", """
            use low
            pub let keep = { x: Int } -> low::used { x = x }
            pub let breaks = { x: Int } -> low::bent { a = x, b = 1 } + 6
        """)
        write("src/upper.mz", """
            use midl
            pub let go = { x: Int } -> midl::keep { x = x }
        """)
        write("src/app.mz", """
            use upper::{ go }

            let one = go { x = 1 }

            let main = {} -> {}
        """)
        val (first, out1) = mez(threads, "check")
        assertEquals(0, first, out1)

        val low = project.resolve("src/low.mz")
        val good = low.readText()
        low.writeText(good.replace("pub let bent = { a: Int, b: Int } -> a + b", "pub let bent = { a: Int, b: Int } -> \"nope\""))
        val (warmExit, warm) = mez(threads, "check")
        val (coldExit, coldOut) = cold(threads)
        assertTrue(coldExit != 0 && "Cannot use '+'" in coldOut, "the premise — cold reports the broken import: $coldOut")
        assertEquals(body(coldOut), body(warm), "warm says what cold says")
        assertEquals(coldExit, warmExit)

        // And healed: passes again, warm.
        low.writeText(good)
        val (healed, out3) = mez(threads, "check")
        assertEquals(0, healed, out3)
        assertEquals(body(out1), body(out3))
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a body edited below a chain is checked as cold, its importers reused by interface`(threads: Int) {
        write("Mezze.toml", """
            [package]
            name = "warm"
            version = "0.1.0"

            [[app]]
            name = "warm"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/base.mz", "pub let bump = { x: Int } -> x + 1")
        write("src/low.mz", "use base\npub let lo = { x: Int } -> base::bump { x = x } + 10")
        write("src/mid.mz", "use low\npub let mi = { x: Int } -> low::lo { x = x } + 100")
        write("src/app.mz", """
            use std::effects::log::{ Console, println }
            use mid::{ mi }

            let main = {} -> perform Console in println { msg = (mi { x = 1 }).to_str {} }
        """)
        val (first, out1) = mez(threads, "check")
        assertEquals(0, first, out1)

        // `low` and `mid` reference what changed: new identities, the same interface.
        val base = project.resolve("src/base.mz")
        base.writeText(base.readText().replace("x + 1", "x + 2"))
        val (warmExit, warm) = mez(threads, "check")
        val (coldExit, coldOut) = cold(threads)
        assertEquals(0, warmExit, warm)
        assertEquals(body(coldOut), body(warm), "warm says what cold says")
        assertEquals(coldExit, warmExit)

        // And a type change through the same chain is reported as cold reports it.
        base.writeText(base.readText().replace("x + 2", "\"two\""))
        val (brokenExit, broken) = mez(threads, "check")
        val (coldBrokenExit, coldBroken) = cold(threads)
        assertTrue(coldBrokenExit != 0, coldBroken)
        assertEquals(body(coldBroken), body(broken))
        assertEquals(coldBrokenExit, brokenExit)
    }
}
