package com.mezze.language.cli.commands

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
 * `mez check` places a span the same way in text and JSON, for every shape of
 * span: one character, several after non-ASCII text, after a tab, over lines.
 * JSON is 1-based with an INCLUSIVE end, columns in UTF-16 code units, and says
 * so in its `positions` field; the text underlines under what a terminal shows.
 */
class CheckSpansTest {

    @TempDir
    lateinit var dir: Path

    private fun check(vararg args: String): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check") + args)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = dir.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "mez did not finish")
        return process.exitValue() to output
    }

    private val source = listOf(
        "let f = { a: Int } -> a",
        "let x = f { a = y }",
        "let u = { s = \"é😀\", n = f { a = \"s\" } }",
        "\tlet t = f { a = \"s\" }",
        "let m: Int = match 1 is",
        "  1 -> \"a\"",
        "  _ -> \"b\"",
    ).joinToString("\n", postfix = "\n")

    @Test
    fun `json locations are 1-based, inclusive and in UTF-16 code units`() {
        dir.resolve("spans.mz").writeText(source)
        val (_, out) = check("--json", "spans.mz")
        val json = Json.parseToJsonElement(out.substring(out.indexOf("\n{") + 1)).jsonObject
        val spans = json["diagnostics"]!!.jsonArray.map { d ->
            val o = d.jsonObject
            val l = o["location"]!!.jsonObject
            "${o["code"]!!.jsonPrimitive.content} " +
                listOf("startLine", "startCol", "endLine", "endCol").joinToString(" ") { l[it]!!.jsonPrimitive.content }
        }
        assertEquals(
            listOf(
                // `"s"` after é (one code unit) and an emoji (two): columns 34..36.
                "T0201 3 34 3 36",
                // After a tab, which is one column.
                "T0201 4 18 4 20",
                // `match` to the last arm, ending at the newline that closes it — not "8:0".
                "T0210 5 14 7 11",
                // One character: start == end.
                "V0702 2 17 2 17",
            ),
            spans,
        )
        assertTrue(json["positions"]!!.jsonPrimitive.content.contains("INCLUSIVE"), out)
    }

    @Test
    fun `text underlines each span where the terminal shows it`() {
        dir.resolve("spans.mz").writeText(source)
        val (_, out) = check("spans.mz")
        val lines = out.lines()
        // A line shows in several snippets, as context; the one it is underlined in has carets after it.
        fun under(shown: String): String =
            lines.indices.firstOrNull { lines[it] == shown && lines.getOrNull(it + 1)?.contains('^') == true }
                ?.let { lines[it + 1] } ?: "no underline under <<$shown>> in:\n$out"
        assertEquals("                                      ^^^", under(" 3 | let u = { s = \"é😀\", n = f { a = \"s\" } }"))
        assertEquals("                         ^^^", under(" 4 |     let t = f { a = \"s\" }"))
        assertEquals("                  ^^^^^^^^^^", under(" 5 | let m: Int = match 1 is"))
        assertEquals("       ^^^^^^^^", under(" 7 |   _ -> \"b\""))
        assertEquals("                     ^", under(" 2 | let x = f { a = y }"))
    }

    /**
     * `return` is no keyword, but `std::effects::early_return` exports a `return` function. Used without its import,
     * `mez check` said only "Did you mean to call an effect operation? Use: Return.return": the stdlib's effects are
     * in scope here, so the name matched the effect's operation before the import was ever looked for.
     */
    @Test
    fun `a return written without its import names the early-return module`() {
        dir.resolve("ret.mz").writeText("let f = { a: Int } -> return { val = a }\n")
        val (_, out) = check("ret.mz")
        assertTrue("'return' is exported by std::effects::early_return — `use std::effects::early_return::{ return }`" in out, out)
        dir.resolve("ret2.mz").writeText("let f = { a: Int } -> return a\n")
        val (_, out2) = check("ret2.mz")
        assertTrue("Mezze has no `return` keyword" in out2 && "perform EarlyReturn" in out2, out2)
    }

    @Test
    fun `a failed import is reported once, not also as unused`() {
        dir.resolve("imports.mz").writeText("use std::nope::{ thing }\nuse std::collections::seq::{ mapp }\nlet a = 1\n")
        val (_, out) = check("imports.mz")
        assertTrue("error[M0801]" in out || "error[M0803]" in out, out)
        assertFalse("W0102" in out, "a name whose import failed is not also unused:\n$out")
        val (_, json) = check("--json", "imports.mz")
        assertFalse("W0102" in json, json)
    }

    @Test
    fun `a parse error's json carries its hint and an inclusive end`() {
        dir.resolve("not.mz").writeText("let a = not 5\n")
        val (_, out) = check("--json", "not.mz")
        val d = Json.parseToJsonElement(out.substring(out.indexOf("\n{") + 1)).jsonObject["diagnostics"]!!.jsonArray.single().jsonObject
        assertEquals("P0139", d["code"]!!.jsonPrimitive.content)
        val l = d["location"]!!.jsonObject
        // `not` is columns 9..11.
        assertEquals(listOf("1", "9", "1", "11"), listOf("startLine", "startCol", "endLine", "endCol").map { l[it]!!.jsonPrimitive.content })
        assertEquals(
            listOf("write `5.not {}`; for an expression, parenthesise it first: `(a == b).not {}`"),
            (d["hints"] as JsonArray).map { it.jsonPrimitive.content },
        )
        assertTrue(d["message"]!!.jsonPrimitive.content.startsWith("Mezze has no `not` operator"), "$d")
    }
}
