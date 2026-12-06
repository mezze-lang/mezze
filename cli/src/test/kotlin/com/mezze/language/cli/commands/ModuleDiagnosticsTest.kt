package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * What `mez check` reports is what the sources say now, however the check got
 * there: every project module's warnings, each as checking it now would give —
 * and after an edit, the same as a check with no store at all.
 *
 * An edit check used to print the previous run's output again, and the
 * modules a program imports had their warnings dropped altogether.
 */
class ModuleDiagnosticsTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    /** `mez check`'s exit code, what it printed, and whether it answered by checking only what the edit reached. */
    private fun check(): Triple<Int, String, Boolean> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check"))
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also {
                it.environment()["MEZZE_HOME"] = project.resolve(".home").toString()
                it.environment()["MEZZE_TIMING"] = "1"
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        val lines = output.lines()
        // The edit check ran, and the program was not checked after it.
        val edit = lines.any { it.startsWith("[timing] <edit> edit-check ") } && lines.none { it.startsWith("[timing] app check-total ") }
        return Triple(process.exitValue(), lines.filterNot { it.startsWith("[timing]") }.joinToString("\n"), edit)
    }

    /** The same sources checked with no store: what every check of them must print. */
    private fun cold(): Pair<Int, String> {
        project.resolve(".mez").toFile().deleteRecursively()
        val (code, out, _) = check()
        return code to out
    }

    /** The output with the time it took taken out: everything else, the closing summary line included, must agree. */
    private fun body(output: String) = output.replace(Regex("""\([0-9.]+ms\)"""), "")

    private fun project() {
        write("Mezze.toml", """
            [package]
            name = "diag"
            version = "0.1.0"

            [[app]]
            name = "diag"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/lib.mz", """
            pub let double = { n: Int } -> n * 2
        """)
        // A module the edits below never reach, with a warning of its own: kept, and reported every time.
        write("src/other.mz", """
            pub let triple = { n: Int } -> do
              let spare = 1
              n * 3
        """)
        write("src/app.mz", """
            use lib::{ double }
            use other::{ triple }

            let four = double { n = 2 }
            let six = triple { n = 2 }

            let main = {} -> {}
        """)
    }

    private val unusedInLib = """
        pub let double = { n: Int } -> do
          let unused = 5
          n * 2
    """

    @Test
    fun `an imported module's warnings are reported`() {
        project()
        val (code, out, _) = check()
        assertEquals(0, code, out)
        assertTrue("`spare` is never used" in out, out)
        assertTrue("other.mz" in out, out)
    }

    @Test
    fun `a replay record keeps where each module's warnings are, not their text, and the replay prints them`() {
        project()
        val (first, out1, _) = check()
        assertEquals(0, first, out1)
        assertTrue("`spare` is never used" in out1, out1)
        val records = project.resolve(".mez/store/check-replay").toFile().listFiles().orEmpty()
        assertTrue(records.isNotEmpty(), "a passing check leaves a record")
        for (r in records) assertFalse("is never used" in r.readText(), "the record holds no warning's text: ${r.readText()}")

        val (second, out2, _) = check()
        assertEquals(0, second, out2)
        assertEquals(body(out1), body(out2), "the replay renders the kept rows as the check printed them")
    }

    @Test
    fun `a replay whose warnings the store no longer has checks again, and reports them`() {
        project()
        val (first, out1, _) = check()
        assertEquals(0, first, out1)
        // A store that no longer keeps the modules checked: the record names rows that are not there.
        val db = project.resolve(".mez/store/src.sqlite").toAbsolutePath()
        java.sql.DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().use { it.executeUpdate("DELETE FROM module_warnings"); it.executeUpdate("DELETE FROM checked_modules") }
        }

        val (second, out2, _) = check()
        assertEquals(0, second, out2)
        assertEquals(body(out1), body(out2))
        // Checked again, the rows are kept again: the next check replays them.
        val (third, out3, _) = check()
        assertEquals(body(out1), body(out3))
        val left = java.sql.DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM module_warnings").use { it.next(); it.getInt(1) } }
        }
        assertEquals(1, left, "`spare`'s row")
    }

    @Test
    fun `a warning an edit introduces is reported, as a cold check reports it`() {
        project()
        val (first, out1, _) = check()
        assertEquals(0, first, out1)
        assertFalse("`unused`" in out1, out1)

        write("src/lib.mz", unusedInLib)
        val (second, out2, edit) = check()
        assertEquals(0, second, out2)
        assertTrue(edit, "the edit is checked by what it reaches: $out2")
        assertTrue("`unused` is never used" in out2, out2)
        assertTrue("`spare` is never used" in out2, "a module the edit did not reach keeps its warning: $out2")

        val (coldCode, coldOut) = cold()
        assertEquals(coldCode, second)
        assertEquals(body(coldOut), body(out2))
    }

    @Test
    fun `a warning an edit removes is no longer reported, as a cold check reports it`() {
        project()
        write("src/lib.mz", unusedInLib)
        val (first, out1, _) = check()
        assertEquals(0, first, out1)
        assertTrue("`unused` is never used" in out1, out1)

        write("src/lib.mz", """
            pub let double = { n: Int } -> n * 4
        """)
        val (second, out2, edit) = check()
        assertEquals(0, second, out2)
        assertTrue(edit, "the edit is checked by what it reaches: $out2")
        assertFalse("`unused`" in out2, out2)
        assertTrue("`spare` is never used" in out2, out2)

        // And unchanged since: the replay says the same.
        val (third, out3, _) = check()
        assertEquals(0, third, out3)
        assertEquals(body(out2), body(out3))

        val (coldCode, coldOut) = cold()
        assertEquals(coldCode, second)
        assertEquals(body(coldOut), body(out2))
    }

    @Test
    fun `an error an edit introduces in an imported module is reported, as a cold check reports it`() {
        project()
        val (first, out1, _) = check()
        assertEquals(0, first, out1)

        write("src/lib.mz", """
            pub let double = { n: Int } -> n * "two"
        """)
        val (second, out2, _) = check()
        assertNotEquals(0, second, out2)
        assertTrue("lib.mz" in out2, out2)

        val (coldCode, coldOut) = cold()
        assertEquals(coldCode, second)
        assertEquals(coldOut.trimEnd(), out2.trimEnd())
    }

    @Test
    fun `a deprecation an edit adds is reported where a module that is not the program uses it`() {
        project()
        write("src/mid.mz", """
            use lib::{ double }

            pub let quad = { n: Int } -> double { n = double { n = n } }
        """)
        write("src/app.mz", """
            use mid::{ quad }
            use other::{ triple }

            let eight = quad { n = 2 }
            let six = triple { n = 2 }

            let main = {} -> {}
        """)
        val (first, out1, _) = check()
        assertEquals(0, first, out1)
        assertFalse("deprecated" in out1, out1)

        write("src/lib.mz", """
            #{ deprecated: True }
            pub let double = { n: Int } -> n * 2
        """)
        val (second, out2, _) = check()
        assertEquals(0, second, out2)
        assertTrue("`double` is deprecated" in out2, out2)

        val (coldCode, coldOut) = cold()
        assertEquals(coldCode, second)
        assertEquals(body(coldOut), body(out2))
    }
}
