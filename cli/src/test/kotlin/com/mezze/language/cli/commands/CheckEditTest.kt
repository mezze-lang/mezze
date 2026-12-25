package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * `mez check` after an edit to imported modules checks what the edit reaches
 * and prints the program's result again where it stands — and whatever it
 * prints, for any edit, is what a check with no store prints.
 */
class CheckEditTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun edit(path: String, from: String, to: String) {
        val file = project.resolve(path)
        val text = Files.readString(file)
        assertTrue(from in text, "$path does not contain `$from`")
        file.writeText(text.replace(from, to))
    }

    /** One `mez check`: its exit code, what it printed (without the time it took), and the phases it timed. */
    private class Ran(val code: Int, val printed: String, val phases: Set<String>)

    private fun check(): Ran {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check", "--types"))
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString(); it.environment()["MEZZE_TIMING"] = "1" }
            .start()
        val lines = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "mez did not finish").lines().let { if (it.last().isEmpty()) it.dropLast(1) else it }
        val timing = lines.filter { it.startsWith("[timing] ") }
        val printed = lines.filter { !it.startsWith("[timing] ") && !it.startsWith("CORE ") }
            .joinToString("\n") { it.replace(Regex("""\(\d+\.\d+ms\)"""), "(T)") }
        return Ran(process.exitValue(), printed, timing.mapTo(HashSet()) { it.split(' ')[2] })
    }

    /** What a check of the sources as they are prints with nothing kept. */
    private fun cold(): Ran {
        val kept = project.resolve(".mez")
        val aside = project.resolve(".mez-aside")
        Files.move(kept, aside)
        try {
            return check()
        } finally {
            kept.toFile().deleteRecursively()
            Files.move(aside, kept)
        }
    }

    private fun writeProject() {
        write("Mezze.toml", """
            [package]
            name = "edit"
            version = "0.1.0"

            [[app]]
            name = "edit"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/base.mz", """
            pub let bump = { x: Int } -> x + 1
            pub let twice = { x: Int } -> x * 2
        """)
        write("src/lib.mz", """
            use base::{ bump }

            pub let double = { n: Int } -> bump { x = n } * 2
        """)
        write("src/other.mz", """
            use base

            pub let quad = { n: Int } -> base::twice { x = n } * 2
        """)
        write("src/app.mz", """
            use lib::{ double }
            use other

            let four = double { n = 2 }
            let eight = other::quad { n = 2 }

            let main = {} -> {}
        """)
    }

    /** The project checked, and said again by the check after it: its first check is on record. */
    private fun passing(): Ran {
        val first = check()
        assertEquals(0, first.code, first.printed)
        assertTrue("check-total" in first.phases)
        val second = check()
        assertEquals(first.printed, second.printed)
        assertFalse("check-total" in second.phases, "a first check keeps what it printed, however soon it is over: ${second.phases}")
        return second
    }

    @Test
    fun `an edit is checked by what it reaches, and prints what a check from nothing prints`() {
        writeProject()
        val first = passing()

        // A body: the program's result stands, and the program is not checked.
        edit("src/base.mz", "x + 1", "x + 3")
        val body = check()
        assertEquals(0, body.code, body.printed)
        assertEquals(first.printed, body.printed)
        assertTrue("edit-check" in body.phases, "checked by what the edit reaches: ${body.phases}")
        assertFalse("check-total" in body.phases, "the program is not checked again: ${body.phases}")
        assertEquals(cold().printed, body.printed)

        // Nothing changed since: said again, nothing checked.
        val again = check()
        assertEquals(body.printed, again.printed)
        assertFalse("edit-check" in again.phases || "check-total" in again.phases, "${again.phases}")

        // A private value added, and the next edit after an edit.
        Files.writeString(project.resolve("src/base.mz"), Files.readString(project.resolve("src/base.mz")) + "let hidden = { x: Int } -> x\n")
        val hidden = check()
        assertEquals(first.printed, hidden.printed)
        assertFalse("check-total" in hidden.phases, "${hidden.phases}")

        // An exported type the program reads: the program is checked, and says what it now is.
        edit("src/lib.mz", "bump { x = n } * 2", "{ v = bump { x = n } }")
        val typed = check()
        assertEquals(0, typed.code, typed.printed)
        assertTrue("check-total" in typed.phases, "the program is checked: ${typed.phases}")
        assertNotEquals(first.printed, typed.printed)
        assertEquals(cold().printed, typed.printed)

        // A module that no longer checks: reported as a check from nothing reports it.
        edit("src/base.mz", "x * 2", "x * \"two\"")
        val broken = check()
        assertNotEquals(0, broken.code, broken.printed)
        val coldBroken = cold()
        assertEquals(coldBroken.code, broken.code)
        assertEquals(coldBroken.printed, broken.printed)

        // Mended: checked again, and then by its edits again.
        edit("src/base.mz", "x * \"two\"", "x * 2")
        val mended = check()
        assertEquals(0, mended.code, mended.printed)
        assertEquals(typed.printed, mended.printed)
        edit("src/base.mz", "x * 2", "x * 4")
        val after = check()
        assertEquals(typed.printed, after.printed)
        assertTrue("edit-check" in after.phases && "check-total" !in after.phases, "${after.phases}")
        assertEquals(cold().printed, after.printed)
    }

    @Test
    fun `an edit to the program's own file, or a file added, is checked as always`() {
        writeProject()
        passing()

        edit("src/app.mz", "let four = double { n = 2 }", "let four = double { n = 3 }\nlet six = 6")
        val entry = check()
        assertEquals(0, entry.code, entry.printed)
        assertTrue("check-total" in entry.phases, "${entry.phases}")
        assertTrue("six" in entry.printed, entry.printed)

        write("src/extra.mz", "pub let one = 1")
        edit("src/base.mz", "x + 1", "x + 5")
        val added = check()
        assertEquals(0, added.code, added.printed)
        assertTrue("check-total" in added.phases, "a file the project did not have: ${added.phases}")
        assertEquals(cold().printed, added.printed)
    }

    /**
     * `use base::{ bump }` names `base::bump` as well as `base`: it might have been a module. Stamping never asks
     * about it, so the project kept does not list it, and an edit to a module that imports this way was taken for
     * one that names a module it did not — and checked as always. MEASURED on a 101-module project whose every
     * module imports an ability so: every edit outside the root module ran the whole check (262 ms, not 6 ms).
     */
    @Test
    fun `an edit to a module that imports items of another is checked by what it reaches`() {
        writeProject()
        val first = passing()

        edit("src/lib.mz", "bump { x = n } * 2", "bump { x = n } * 5")
        val body = check()
        assertEquals(0, body.code, body.printed)
        assertEquals(first.printed, body.printed)
        assertTrue("edit-check" in body.phases && "check-total" !in body.phases, "${body.phases}")
        assertEquals(cold().printed, body.printed)
    }
}
