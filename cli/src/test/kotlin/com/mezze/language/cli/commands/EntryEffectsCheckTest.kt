package com.mezze.language.cli.commands

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * An app's DECLARED entry — whatever `[[app]] entry = "…"` names, `main` or not — must handle every effect it
 * performs: an effect left on its row, or an open row, is V0514 at the entry's name, with how to handle each effect
 * and the performers there are for it. A function that is not the entry may let its effects flow to its caller.
 * `mez check` holds the first app (or the one `--app` names) to it, and a file checked on its own is when an app names it.
 */
class EntryEffectsCheckTest {

    @TempDir
    lateinit var dir: Path

    private fun mez(vararg args: String): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = dir.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "mez did not finish")
        return process.exitValue() to output
    }

    /** A project of the given apps (name to path and entry) and source files. */
    private fun project(apps: List<Triple<String, String, String>>, files: Map<String, String>) {
        dir.resolve("Mezze.toml").writeText(buildString {
            append("[package]\nname = \"p\"\nversion = \"0.1.0\"\n")
            for ((name, path, entry) in apps) append("\n[[app]]\nname = \"$name\"\npath = \"$path\"\nentry = \"$entry\"\n")
        })
        for ((path, text) in files) dir.resolve(path).also { it.parent.toFile().mkdirs() }.writeText(text)
    }

    private val audit = """
        effect Audit where {
          record: { msg: Str } -> {} <Audit>
        }

        impl Audit for Silent where {
          record = { msg } -> {}
        }
    """.trimIndent() + "\n"

    @Test
    fun `an entry named start that leaves a user effect is refused at its name, with the performers for it`() {
        project(listOf(Triple("p", "src/app.mz", "start")), mapOf(
            "src/audit.mz" to audit,
            "src/app.mz" to """
                use audit::{ Audit }
                use std::effects::log::{ Console, println }

                let helper = {} -> Audit.record { msg = "x" }

                pub let start: {} -> {} <Audit, *> = {} -> perform Console in do
                  helper {}
                  println { msg = "hi" }
            """.trimIndent() + "\n",
        ))
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        assertTrue("error[V0514]: Entry 'start' leaves Audit unhandled" in out, out)
        assertTrue("--> src/app.mz:6:9" in out, "at the entry's name: $out")
        assertTrue("Performers for it: `Silent` (from `audit`)" in out, out)
        assertTrue("Handle every effect inside the entry: wrap its body in `perform <Performer> in …`" in out, out)
        // The non-entry `helper` performs Audit too, and is not the entry's business.
        assertEquals(1, Regex("error\\[").findAll(out).count(), out)
    }

    @Test
    fun `an entry named main that leaves a stdlib effect is refused, naming the stdlib performers`() {
        project(listOf(Triple("p", "src/app.mz", "main")), mapOf(
            "src/app.mz" to "use std::effects::log::{ println }\n\npub let main = {} -> println { msg = \"hi\" }\n",
        ))
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        assertTrue("error[V0514]: Entry 'main' leaves Log unhandled" in out, out)
        assertTrue("--> src/app.mz:3:9" in out, out)
        assertTrue("Log: Wrap it in `perform Console in …`" in out, "the effect author's advice: $out")
        assertTrue(Regex("Performers for it: [^\n]*`Console`[^\n]*\\(from `std::effects::log`\\)").containsMatchIn(out), out)
    }

    /**
     * An entry whose row is OPEN — here a row variable it gets from a function that passes its callback's row
     * through — leaves "whatever flows through" to a caller there is none of. It used to pass: the rule looked only
     * for concrete effects on the row.
     */
    @Test
    fun `an entry with an open row is refused`() {
        project(listOf(Triple("p", "src/app.mz", "main")), mapOf(
            "src/app.mz" to "let pass: { f: {} -> {} <...> } -> ({} -> {} <...>) = { f } -> f\n\npub let main = pass { f = {} -> {} }\n",
        ))
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        assertTrue("error[V0514]: Entry 'main' has an open effect row" in out, out)
        assertTrue("--> src/app.mz:3:9" in out, out)
        assertTrue("close the entry's row" in out, out)
    }

    @Test
    fun `main is not special - a function named main that is not the entry may leave its effects`() {
        project(listOf(Triple("p", "src/app.mz", "start")), mapOf(
            "src/app.mz" to """
                use std::effects::log::{ Console, println }

                let main = {} -> println { msg = "not the entry" }

                pub let start = {} -> perform Console in main {}
            """.trimIndent() + "\n",
        ))
        val (code, out) = mez("check")
        assertEquals(0, code, out)
        assertTrue("Check passed: p" in out, out)
    }

    @Test
    fun `an entry that handles everything passes, beside non-entry functions that perform`() {
        project(listOf(Triple("p", "src/app.mz", "main")), mapOf(
            "src/audit.mz" to audit,
            "src/app.mz" to """
                use audit::{ Audit, Silent }
                use std::effects::log::{ Console, println }

                pub let note = {} -> do
                  Audit.record { msg = "x" }
                  println { msg = "noted" }

                pub let main = {} -> perform Console in perform Silent in note {}
            """.trimIndent() + "\n",
        ))
        val (code, out) = mez("check", "--types")
        assertEquals(0, code, out)
        assertTrue("note : {} -> {} <Audit, Log>" in out || "note : {} -> {} <Log, Audit>" in out, out)
        assertFalse("V0514" in out, out)
    }

    @Test
    fun `json carries the code, the place and the hints`() {
        project(listOf(Triple("p", "src/app.mz", "go")), mapOf(
            "src/audit.mz" to audit,
            "src/app.mz" to "use audit::{ Audit }\n\npub let go = {} -> Audit.record { msg = \"x\" }\n",
        ))
        val (code, out) = mez("check", "--json")
        assertEquals(4, code, out)
        val json = Json.parseToJsonElement(out.substring(out.indexOf("{"))).jsonObject
        val d = json["diagnostics"]!!.jsonArray.map { it.jsonObject }.single { it["code"]?.jsonPrimitive?.content == "V0514" }
        val loc = d["location"] as JsonObject
        assertEquals("src/app.mz", loc["file"]!!.jsonPrimitive.content)
        assertEquals(3, loc["startLine"]!!.jsonPrimitive.content.toInt())
        assertEquals(9, loc["startCol"]!!.jsonPrimitive.content.toInt())
        assertTrue(d["message"]!!.jsonPrimitive.content.startsWith("Entry 'go' leaves Audit unhandled"), d.toString())
        assertTrue(d["hints"]!!.jsonArray.any { "`Silent`" in it.jsonPrimitive.content }, d.toString())
    }

    @Test
    fun `plain check holds the first app's entry to the rule - --app names another`() {
        project(
            listOf(Triple("good", "src/good.mz", "main"), Triple("bad", "src/bad.mz", "start")),
            mapOf(
                "src/audit.mz" to audit,
                "src/good.mz" to "use std::effects::log::{ Console, println }\n\npub let main = {} -> perform Console in println { msg = \"ok\" }\n",
                "src/bad.mz" to "use audit::{ Audit }\n\npub let start = {} -> Audit.record { msg = \"x\" }\n",
            ),
        )
        // No `--app`: the first app Mezze.toml lists, and only it.
        val (code, out) = mez("check")
        assertEquals(0, code, out)
        assertTrue("Check passed: good" in out, out)
        assertTrue("V0514" !in out && "src/bad.mz" !in out, "the second app is not checked: $out")
        // `--app` names the one to check.
        assertEquals(0, mez("check", "--app", "good").first)
        val (badCode, badOut) = mez("check", "--app", "bad")
        assertEquals(4, badCode, badOut)
        assertTrue("error[V0514]: Entry 'start' leaves Audit unhandled" in badOut && "--> src/bad.mz:3:9" in badOut, badOut)
    }

    /** Two apps: `good` handles its effects, `bad` (listed second) leaves Audit unhandled. */
    private fun goodThenBad() = project(
        listOf(Triple("good", "src/good.mz", "main"), Triple("bad", "src/bad.mz", "start")),
        mapOf(
            "src/audit.mz" to audit,
            "src/good.mz" to "use std::effects::log::{ Console, println }\n\npub let main = {} -> perform Console in println { msg = \"ok\" }\n",
            "src/bad.mz" to "use audit::{ Audit }\n\npub let start = {} -> Audit.record { msg = \"x\" }\n",
        ),
    )

    @Test
    fun `--app-all checks every app - one that leaves an effect fails the run, and the summary names it`() {
        goodThenBad()
        val (code, out) = mez("check", "--app-all")
        assertEquals(4, code, out)
        assertTrue("Check passed: good" in out, out)
        assertTrue("error[V0514]: Entry 'start' leaves Audit unhandled" in out && "--> src/bad.mz:3:9" in out, out)
        assertTrue("✗ Checked 2 apps: 1 passed, 1 failed (bad)" in out, out)
        // Again, from what the first run kept: the same answer.
        val (again, againOut) = mez("check", "--app-all")
        assertEquals(4, again, againOut)
        assertTrue("✗ Checked 2 apps: 1 passed, 1 failed (bad)" in againOut, againOut)
    }

    @Test
    fun `--app-all passes when every app does`() {
        goodThenBad()
        dir.resolve("src/bad.mz").writeText("use audit::{ Audit }\n\npub let start = {} -> perform Silent in Audit.record { msg = \"x\" }\n")
        val (code, out) = mez("check", "--app-all")
        assertEquals(0, code, out)
        assertTrue(out.lines().any { Regex("""✓ Checked 2 apps: 2 passed \(\d+\.\dms total\)""").matches(it) }, out)
    }

    @Test
    fun `--app and --app-all can't be mixed, and only check and build take --app-all`() {
        goodThenBad()
        val (mixed, mixedOut) = mez("check", "--app", "good", "--app-all")
        assertEquals(1, mixed, mixedOut)
        assertTrue("1 problem in the configuration — nothing was run" in mixedOut, mixedOut)
        assertTrue("flag --app-all" in mixedOut, mixedOut)
        assertTrue("can't be used with `--app good`: `mez check` takes one of one app (`--app <name>`), " +
            "every app (`--app-all`) or one file (`<file.mz>`)" in mixedOut, mixedOut)
        assertTrue("run `mez check --app good`, or `mez check --app-all`" in mixedOut, mixedOut)
        assertTrue("Check passed" !in mixedOut, "nothing is checked: $mixedOut")
        val (dev, devOut) = mez("dev", "--app-all")
        assertEquals(1, dev, devOut)
        assertTrue("`mez dev` has no option `--app-all`; it is for `mez build` and `mez check`" in devOut, devOut)
        val (file, fileOut) = mez("check", "src/good.mz", "--app-all")
        assertEquals(1, file, fileOut)
        assertTrue("1 problem in the configuration — nothing was run" in fileOut, fileOut)
        assertTrue("run `mez check src/good.mz`, or `mez check --app-all`" in fileOut, fileOut)
    }

    @Test
    fun `a file checked on its own is held to the rule when an app names it, and only then`() {
        project(listOf(Triple("p", "src/app.mz", "start")), mapOf(
            "src/lib.mz" to "use std::effects::log::{ println }\n\npub let shout = {} -> println { msg = \"lib\" }\n",
            "src/app.mz" to "use std::effects::log::{ println }\n\npub let start = {} -> println { msg = \"hi\" }\n",
        ))
        val (appCode, appOut) = mez("check", "src/app.mz")
        assertEquals(4, appCode, appOut)
        assertTrue("error[V0514]: Entry 'start' leaves Log unhandled" in appOut, appOut)
        val (libCode, libOut) = mez("check", "src/lib.mz")
        assertEquals(0, libCode, libOut)
        assertFalse("V0514" in libOut, libOut)
    }
}
