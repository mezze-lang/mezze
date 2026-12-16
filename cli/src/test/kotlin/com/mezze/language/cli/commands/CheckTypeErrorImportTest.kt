package com.mezze.language.cli.commands

import kotlinx.serialization.json.Json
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
 * `mez check` of a project one of whose modules has a type error: the error is reported once, in
 * that module's file; an importer of what checked there has nothing to say of its own code but one
 * warning at its `use`; an importer of a name that failed to check gets one error at the import,
 * none at its uses. In text and in JSON. The check fails, and a fixed module is never replayed as
 * broken, nor a broken one as fixed.
 */
class CheckTypeErrorImportTest {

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

    private val brokenLib = "pub let one = 1\n\npub let two = 1 + \"a\"\n\npub let three = two + 1\n"
    private val fixedLib = "pub let one = 1\n\npub let two = 1 + 2\n\npub let three = two + 1\n"

    private fun project(app: String) {
        dir.resolve("Mezze.toml").writeText("[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"main\"\n\n[dependencies]\n")
        dir.resolve("src").toFile().mkdirs()
        dir.resolve("src/lib.mz").writeText(brokenLib)
        dir.resolve("src/app.mz").writeText(app)
    }

    @Test
    fun `an importer of a module with a type error gets what checked, one error per name that did not, and a warning at its use`() {
        project("use lib::{ one, two, three }\n\nlet total = {} -> one + two + three\n\nlet main = {} -> {}\n")
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        assertEquals(1, Regex("error\\[V0402]").findAll(out).count(), "lib's error, once: $out")
        assertTrue("src/lib.mz:3:19" in out, out)
        assertTrue("error[M0804]: 'two' in module 'lib' has a type error (src/lib.mz:3:19) — fix it there" in out && "src/app.mz:1:17" in out, out)
        assertTrue("error[M0804]: 'three' in module 'lib' uses 'two', which has a type error (src/lib.mz:3:19) — fix it there" in out && "src/app.mz:1:22" in out, out)
        assertTrue("warning[W0601]: Module 'lib' has 1 type error (src/lib.mz:3:19): its declarations that failed to check are missing until it is fixed" in out, out)
        // The uses of `two` and `three` are not "undefined": the import says why they are missing.
        assertFalse("V0702" in out || "Undefined" in out, out)
        assertFalse("Module 'lib' has errors" in out, out)
    }

    @Test
    fun `json says the same, each once`() {
        project("use lib::{ one, two }\n\nlet total = {} -> one + two\n\nlet main = {} -> {}\n")
        val (code, out) = mez("check", "--json")
        assertEquals(4, code, out)
        val json = Json.parseToJsonElement(out.substring(out.indexOf("{"))).jsonObject
        val said = json["diagnostics"]!!.jsonArray.map { d ->
            val o = d.jsonObject
            val l = o["location"]!!.jsonObject
            "${o["severity"]!!.jsonPrimitive.content} ${o["code"]?.jsonPrimitive?.content} ${l["file"]!!.jsonPrimitive.content}:${l["startLine"]!!.jsonPrimitive.content}:${l["startCol"]!!.jsonPrimitive.content}"
        }
        assertEquals(
            setOf("error V0402 src/lib.mz:3:19", "error M0804 src/app.mz:1:17", "warning W0601 src/app.mz:1:1"),
            said.filter { it.startsWith("error") || "W0601" in it }.toSet(),
            said.toString(),
        )
        assertEquals(3, said.count { it.startsWith("error") || "W0601" in it }, "each once: $said")
    }

    @Test
    fun `fixing the module passes, and breaking it again fails again - no run replays another`() {
        project("use lib::{ one }\n\nlet total = {} -> one + 1\n\nlet main = {} -> {}\n")
        // A file written within the times' granularity of a check is read again: wait it out, so a replay is possible.
        fun settle() = Thread.sleep(2_100)
        assertEquals(4, mez("check").first)
        settle()
        assertEquals(4, mez("check").first, "broken, again")
        dir.resolve("src/lib.mz").writeText(fixedLib); settle()
        assertEquals(0, mez("check").first, "fixed")
        settle()
        assertEquals(0, mez("check").first, "fixed, again")
        dir.resolve("src/lib.mz").writeText(brokenLib); settle()
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        // The only error is lib's, in its file (with errors, only the files that have them are shown).
        assertTrue("src/lib.mz:3:19" in out && "1 error" in out, out)
        settle()
        assertEquals(4, mez("check").first, "broken, again")
    }

    @Test
    fun `build refuses while an imported module has a type error`() {
        project("use lib::{ one }\n\nlet main = {} -> one\n")
        val (code, out) = mez("build")
        assertTrue(code != 0, out)
        assertTrue("src/lib.mz:3:19" in out, out)
    }
}
