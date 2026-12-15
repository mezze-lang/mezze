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
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A file with several syntax errors: `mez check` reports every one, where it is, in text and in
 * JSON; checks the declarations that parsed; and says nothing of a declaration only because it
 * names a broken one. `mez fmt` leaves such a file as it is.
 */
class CheckParseRecoveryTest {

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

    private val source = listOf(
        "let a = 1",
        "",
        "let bad1 = if then else",
        "",
        "let uses_bad = bad1 + 1",
        "",
        "let b = a + \"x\"",
        "",
        "let bad2 = [1, 2,",
        "",
        "let c = a",
    ).joinToString("\n", postfix = "\n")

    @Test
    fun `text lists every syntax error, then the type errors of what parsed and does not depend on them`() {
        dir.resolve("broken.mz").writeText(source)
        val (code, out) = mez("check", "broken.mz")
        assertEquals(3, code, out)
        assertTrue("error: Expected an expression, but got 'then'" in out && "broken.mz:3:15" in out, out)
        assertTrue("error[P0140]: This `[` is never closed" in out && "broken.mz:9:12" in out, out)
        // `b` parsed and is wrong on its own.
        assertTrue("error[V0402]" in out && "broken.mz:7:13" in out, out)
        // `uses_bad` is only wrong because `bad1` is missing: not reported.
        assertFalse("V0702" in out || "Undefined variable" in out, out)
        assertTrue("(3 errors: 2 parse + 1 type)" in out, out)
    }

    @Test
    fun `json carries every error with its exact inclusive span`() {
        dir.resolve("broken.mz").writeText(source)
        val (code, out) = mez("check", "--json", "broken.mz")
        assertEquals(3, code, out)
        val json = Json.parseToJsonElement(out.substring(out.indexOf("{"))).jsonObject
        val spans = json["diagnostics"]!!.jsonArray.filter { it.jsonObject["severity"]!!.jsonPrimitive.content == "error" }.map { d ->
            val o = d.jsonObject
            val l = o["location"]!!.jsonObject
            "${o["code"]?.jsonPrimitive?.content} " + listOf("startLine", "startCol", "endLine", "endCol").joinToString(" ") { l[it]!!.jsonPrimitive.content }
        }
        assertEquals(
            listOf(
                // `then`: columns 15..18.
                "null 3 15 3 18",
                // The `[` still open.
                "P0140 9 12 9 12",
                "V0402 7 13 7 15",
            ),
            spans,
        )
    }

    @Test
    fun `every syntax error of an imported module is reported`() {
        dir.resolve("Mezze.toml").writeText("[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"main\"\n\n[dependencies]\n")
        dir.resolve("src").toFile().mkdirs()
        dir.resolve("src/lib.mz").writeText("pub let one = 1\n\npub let bad1 = if then else\n\npub let bad2 = [1, 2,\n\npub let three = 3\n")
        dir.resolve("src/app.mz").writeText("use lib::{ one }\n\nlet main = {} -> one\n")
        val (_, out) = mez("check")
        assertTrue("src/lib.mz:3:19" in out, out)
        assertTrue("This `[` is never closed" in out && "src/lib.mz:5:16" in out, out)
    }

    @Test
    fun `fmt leaves a file with syntax errors as it is, and says every error`() {
        dir.resolve("broken.mz").writeText(source)
        val (code, out) = mez("fmt", "broken.mz")
        assertEquals(1, code, out)
        assertEquals(source, dir.resolve("broken.mz").readText())
        assertTrue("broken.mz:3:15" in out && "broken.mz:9:12" in out, out)
        assertTrue("Not formatted: broken.mz has syntax errors" in out, out)
        assertFalse("already formatted" in out, out)
    }
}
