package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * How `mez check` lays out what it found (the user's rule, 2026-12-06):
 *
 *  - diagnostics grouped by file, files in path order;
 *  - with errors: every error, and beside each file's errors that file's warnings (a constant condition);
 *    warnings in files without errors only counted. The import of `parse`, which the undefined `pars` is
 *    told it means, is not called unused: removing it would undo the fix;
 *  - with none: every warning;
 *  - always one closing summary line: `Checked N modules: E errors, W warnings shown (K more warnings in
 *    other files)`, or clean `Checked N modules: 0 errors, W warnings`;
 *  - `--json` lists everything, unfiltered;
 *  - an edit check and a replay print what a cold check prints.
 */
class CheckOutputLayoutTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun check(vararg args: String): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check") + args)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "mez did not finish")
        return process.exitValue() to output
    }

    private fun cold(vararg args: String): Pair<Int, String> {
        project.resolve(".mez").toFile().deleteRecursively()
        return check(*args)
    }

    private fun body(output: String) = output.replace(Regex("""\([0-9.]+ms\)"""), "")

    private fun lastLine(output: String) = output.trimEnd().lines().last()

    /** app.mz imports lib (one warning) and other (one warning); the program has one warning of its own. */
    private fun project() {
        write("Mezze.toml", """
            [package]
            name = "layout"
            version = "0.1.0"

            [[app]]
            name = "layout"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/lib.mz", """
            pub let double = { n: Int } -> do
              let unused = 5
              n * 2

            pub let parse = { n: Int } -> n
        """)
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

            let main = {} -> do
              let idle = 3
              {}
        """)
    }

    /** The program, failing: an undefined `pars` (`parse` is imported), and a constant condition. */
    private fun failingApp() = write("src/app.mz", """
        use lib::{ double, parse }
        use other::{ triple }

        let four = double { n = 2 }
        let six = triple { n = 2 }
        let seven = pars { n = 7 }

        let main = {} -> if True then {} else {}
    """)

    /** Without `--types` a passing check says only that it passed; with it, every declaration's type too. */
    @Test
    fun `types are printed only with --types`() {
        write("Mezze.toml", """
            [package]
            name = "plain"
            version = "0.1.0"

            [[app]]
            name = "plain"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/app.mz", """
            let add = { a: Int, b: Int } -> a + b

            let main = {} -> {}
        """)
        val (rc, out) = cold()
        assertEquals(0, rc, out)
        assertTrue("add :" !in out, "no types by default: $out")
        assertTrue(out.lines().any { it.startsWith("✓ Check passed: plain (") }, out)
        val (typedRc, typed) = cold("--types")
        assertEquals(0, typedRc, typed)
        assertTrue(typed.lines().any { it.trim() == "add : { a: Int, b: Int } -> Int" }, typed)
    }

    /** A type is listed as a value is, its shape after the colon: the line an editor's hover shows for it too. */
    @Test
    fun `a type declaration is listed with its shape, as a value is with its type`() {
        write("Mezze.toml", """
            [package]
            name = "types"
            version = "0.1.0"

            [[app]]
            name = "types"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/app.mz", """
            type Recipe = { name: Str, grams: Int }
            pub type Shape = | Circle { r: Int }, Dot |
            type Pair 'k 'v = { l: 'k, r: Option 'v }
            newtype Meters = Float

            let main = {} -> {}
        """)
        val (rc, out) = cold("--types")
        assertEquals(0, rc, out)
        val lines = out.lines()
        for (expected in listOf(
            "Recipe : { name: Str, grams: Int }",
            "pub Shape : | Circle { r: Int }, Dot |",
            "Pair 'k 'v : { l: 'k, r: Option 'v }",
            "Meters : newtype Float",
            "main : {} -> {}",
        )) assertTrue(expected in lines, "expected the line `$expected` in:\n$out")
        assertTrue(lines.none { it.startsWith("type ") }, "no bare `type Name` line:\n$out")
    }

    @Test
    fun `a clean check prints every warning, by file in path order, and ends with the summary`() {
        project()
        val (code, out) = cold()
        assertEquals(0, code, out)
        val app = out.indexOf("`idle` is never used")
        val lib = out.indexOf("`unused` is never used")
        val other = out.indexOf("`spare` is never used")
        assertTrue(app >= 0 && lib >= 0 && other >= 0, out)
        assertTrue(app < lib && lib < other, "src/app.mz, src/lib.mz, src/other.mz, in that order: $out")
        assertEquals("Checked 3 modules: 0 errors, 3 warnings", lastLine(out), out)
    }

    @Test
    fun `with errors, a file with errors shows its own warnings and other files' are only counted`() {
        project()
        failingApp()
        val (code, out) = cold()
        assertEquals(4, code, out)
        assertTrue("pars" in out, "the error: $out")
        assertTrue("Did you mean: parse" in out, "the error names the import it meant: $out")
        assertTrue("W0302" in out, "the file's own warning beside it: $out")
        assertFalse("Unused import: 'parse'" in out, "the import the fix needs is not called unused: $out")
        assertFalse("`unused` is never used" in out, "lib.mz has no errors: its warning is counted, not shown: $out")
        assertFalse("`spare` is never used" in out, "other.mz has no errors: its warning is counted, not shown: $out")
        assertEquals("Checked 3 modules: 1 error, 1 warning shown (2 more warnings in other files)", lastLine(out), out)
    }

    @Test
    fun `json lists every error and every warning, none held back`() {
        project()
        failingApp()
        val (code, out) = cold("--json")
        assertEquals(4, code, out)
        assertTrue("never used" in out && "`unused`" in out && "`spare`" in out, "every file's warnings: $out")
        assertTrue("pars" in out, out)
        assertTrue("\"warnings\": 3" in out || "\"warnings\":3" in out, "the summary counts all three: $out")
    }

    @Test
    fun `the summary agrees in number`() {
        assertEquals("Checked 1 module: 0 errors, 1 warning", CheckReport.summary(1, CheckReport.Counts(0, 1, 1)))
        assertEquals("Checked 2 modules: 0 errors, 0 warnings", CheckReport.summary(2, CheckReport.Counts(0, 0, 0)))
        assertEquals("Checked 2 modules: 1 error, 0 warnings shown (1 more warning in other files)", CheckReport.summary(2, CheckReport.Counts(1, 1, 0)))
        assertEquals("Checked 5 modules: 2 errors, 2 warnings shown", CheckReport.summary(5, CheckReport.Counts(2, 2, 2)))
    }

    @Test
    fun `a replay and an edit check print what a cold check prints`() {
        project()
        val (c1, first) = check()
        assertEquals(0, c1, first)
        val (c2, replay) = check()
        assertEquals(0, c2, replay)
        assertEquals(body(first), body(replay), "the replay")

        // An edit to lib alone: checked by what it reaches; a new warning in lib.
        write("src/lib.mz", """
            pub let double = { n: Int } -> do
              let unused = 5
              let also = 6
              n * 2

            pub let parse = { n: Int } -> n
        """)
        val (c3, edited) = check()
        assertEquals(0, c3, edited)
        assertTrue("`also` is never used" in edited, edited)
        assertEquals("Checked 3 modules: 0 errors, 4 warnings", lastLine(edited), edited)
        val (c4, coldOut) = cold()
        assertEquals(c4, c3)
        assertEquals(body(coldOut), body(edited), "the edit check")
    }

    @Test
    fun `an ability clashing with the prelude's is a diagnostic like any other, naming where the other one comes from`() {
        // Nothing is imported: the prelude's `Eq` is in scope all the same, and the diagnostic says so. It is the file's
        // result, so the report closes with the summary line every check prints.
        write("clash.mz", """
            ability Eq for 'a where { eq: { it: 'a, other: 'a } -> Bool }

            let main = {} -> 1
        """)
        val (code, out) = cold("clash.mz")
        assertEquals(4, code, out)
        assertTrue(
            "error[V0701]: `Eq` is the standard library's ability (std::abilities::compare, always in scope through the prelude), " +
                "and it already declares `eq`" in out,
            out,
        )
        assertTrue("clash.mz:1:27" in out, out)
        assertTrue("= hint: to give your type the standard `Eq`, implement it instead of declaring it: `impl Eq for T where { eq = { it, r } -> … }`" in out, out)
        assertFalse("Exception" in out || "\tat " in out, out)
        assertEquals("Checked 1 module: 1 error, 0 warnings shown", lastLine(out), out)
    }
}
