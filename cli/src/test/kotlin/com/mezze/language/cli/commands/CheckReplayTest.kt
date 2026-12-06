package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * A check with nothing changed since the last that passed prints what that one
 * printed — and any change to what it read is checked, never replayed.
 */
class CheckReplayTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun mez(vararg args: String): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        return process.exitValue() to output
    }

    /** The output with the time it took taken out: everything else, the closing summary line included, must agree. */
    private fun body(output: String) = output.replace(Regex("""\([0-9.]+ms\)"""), "")

    @Test
    fun `an unchanged project prints the same, and a change is checked`() {
        write("Mezze.toml", """
            [package]
            name = "replay"
            version = "0.1.0"

            [[app]]
            name = "replay"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/lib.mz", """
            pub let double = { n: Int } -> n * 2
        """)
        write("src/app.mz", """
            use lib::{ double }

            let four = double { n = 2 }

            let main = {} -> {}
        """)

        val (first, out1) = mez("check")
        assertEquals(0, first, out1)
        val (second, out2) = mez("check")
        assertEquals(0, second, out2)
        assertEquals(body(out1), body(out2), "the replay prints what the check printed")
        assertTrue("four" in out2, out2)

        // An imported module now fails to check: a replay would pass it.
        write("src/lib.mz", """
            pub let double = { n: Int } -> n * "two"
        """)
        val (third, out3) = mez("check")
        assertNotEquals(0, third, "a changed module is checked, not replayed: $out3")
    }

    @Test
    fun `one changed file among many is checked, not replayed`() {
        write("Mezze.toml", """
            [package]
            name = "replay"
            version = "0.1.0"

            [[app]]
            name = "replay"
            path = "src/app.mz"
            entry = "main"
        """)
        // Many files, as a project has: they are read and compared together, and one that differs must still refuse the replay.
        val libs = (1..24).map { "lib$it" }
        for (l in libs) write("src/$l.mz", "pub let f = { n: Int } -> n + ${libs.indexOf(l)}")
        write("src/app.mz", libs.joinToString("\n") { "use $it" } + "\nlet a = lib1::f { n = 1 }\nlet main = {} -> {}")
        val (first, out1) = mez("check")
        assertEquals(0, first, out1)
        val (second, out2) = mez("check")
        assertEquals(body(out1), body(out2), "the replay prints what the check printed")

        for (changed in listOf("lib1", "lib13", "lib24")) {
            val file = project.resolve("src/$changed.mz")
            val before = java.nio.file.Files.readString(file)
            write("src/$changed.mz", "pub let f = { n: Int } -> n * \"two\"")
            val (code, out) = mez("check")
            assertNotEquals(0, code, "a changed $changed is checked, not replayed: $out")
            file.writeText(before)
            val (healed, outH) = mez("check")
            assertEquals(0, healed, outH)
        }
    }

    /**
     * Sources last written long ago are taken as unchanged by their size and
     * times, unread: a source given other text keeps its modification time (as a
     * restore or a checkout may) and is still checked, by its size.
     */
    @Test
    fun `a source rewritten with its old modification time is checked, not replayed`() {
        write("Mezze.toml", """
            [package]
            name = "replay"
            version = "0.1.0"

            [[app]]
            name = "replay"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/lib.mz", """
            pub let double = { n: Int } -> n * 2
        """)
        write("src/app.mz", """
            use lib::{ double }

            let four = double { n = 2 }

            let main = {} -> {}
        """)
        val hourAgo = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 3_600_000)
        for (f in listOf("Mezze.toml", "src/lib.mz", "src/app.mz")) java.nio.file.Files.setLastModifiedTime(project.resolve(f), hourAgo)
        val (first, out1) = mez("check")
        assertEquals(0, first, out1)
        val (second, out2) = mez("check")
        assertEquals(0, second, out2)
        assertEquals(body(out1), body(out2), "the replay prints what the check printed")

        val lib = project.resolve("src/lib.mz")
        val before = java.nio.file.Files.readString(lib)
        lib.writeText("pub let double = { n: Int } -> n * \"two\"\n")
        java.nio.file.Files.setLastModifiedTime(lib, hourAgo)
        val (third, out3) = mez("check")
        assertNotEquals(0, third, "a source with other text and its old time is checked, not replayed: $out3")
        lib.writeText(before)
        java.nio.file.Files.setLastModifiedTime(lib, hourAgo)
        val (fourth, out4) = mez("check")
        assertEquals(0, fourth, out4)
        assertEquals(body(out1), body(out4))
    }

    /**
     * The record travels with `.mez`. It used to list the files it read by
     * ABSOLUTE path, so a copy of the project re-verified the ORIGINAL's files —
     * which still matched themselves — and replayed the original's "Check passed"
     * over sources that no longer passed. MEASURED on a copied scratch project:
     * `src/app.mz` had gained a V0406 error and `mez check` kept passing until
     * `.mez` was deleted.
     */
    @Test
    fun `a copied project is checked against its own files, not the original's`() {
        write("Mezze.toml", """
            [package]
            name = "replay"
            version = "0.1.0"

            [[app]]
            name = "replay"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/lib.mz", """
            pub let double = { n: Int } -> n * 2
        """)
        write("src/app.mz", """
            use lib::{ double }

            let four = double { n = 2 }

            let main = {} -> {}
        """)
        val (first, out1) = mez("check")
        assertEquals(0, first, out1)

        // Copy the whole project, `.mez` included, then break a source IN THE COPY.
        // The original is untouched, so a record keyed by absolute paths still
        // verifies — against the wrong directory.
        val copy = project.resolveSibling(project.fileName.toString() + "-copy")
        project.toFile().copyRecursively(copy.toFile(), overwrite = true)
        copy.resolve("src/lib.mz").writeText("pub let double = { n: Int } -> n * \"two\"\n")

        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check"))
            .directory(copy.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = copy.resolve(".home").toString() }
            .start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        assertNotEquals(0, process.exitValue(), "the copy's own broken source must fail its check, not replay the original's pass: $out")
    }

    /**
     * A replay answers from its record alone: the project store (SQLite, its native library, its schema checks)
     * is not opened. MEASURED: opening it was 140 ms of a 145 ms unchanged check of a 101-module project. Here
     * the store is made unreadable after the first check; a replay that opened it would find it so, and rebuild it.
     */
    @Test
    fun `an unchanged project is replayed without opening its store`() {
        write("Mezze.toml", """
            [package]
            name = "replay"
            version = "0.1.0"

            [[app]]
            name = "replay"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/lib.mz", """
            pub let double = { n: Int } -> n * 2
        """)
        write("src/app.mz", """
            use lib::{ double }

            let four = double { n = 2 }

            let main = {} -> {}
        """)
        val (first, out1) = mez("check")
        assertEquals(0, first, out1)

        val storeDir = project.resolve(".mez/store").toFile()
        val src = java.io.File(storeDir, "src.sqlite")
        assertTrue(src.isFile, "the first check made a store")
        for (suffix in listOf("-wal", "-shm", "-journal")) java.io.File(storeDir, "src.sqlite$suffix").delete()
        src.writeText("not a database")

        val (second, out2) = mez("check")
        assertEquals(0, second, out2)
        assertEquals(body(out1), body(out2), "the replay prints what the check printed")
        assertEquals("not a database", src.readText(), "the replay did not open the store: $out2")
    }
}
