package com.mezze.language.cli.commands

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * `mez check` shows a warning's hints as an error's (`= hint: …`), and `--json` gives a warning's fixes: the program's
 * own warnings and another project module's, freshly checked and replayed from the store. Warnings carried none —
 * an unused import had no remove-import fix in JSON, only in the editor.
 */
class CheckWarningFixesTest {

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

    private fun project(app: String) {
        dir.resolve("Mezze.toml").writeText("[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"main\"\n\n[dependencies]\n")
        dir.resolve("src").toFile().mkdirs()
        dir.resolve("src/lib.mz").writeText("use std::effects::log::{ println, warn }\n\npub let one = {} -> println { msg = \"x\" }\n")
        dir.resolve("src/broken.mz").writeText("pub let fine = 1\n\npub let bad = 1 + \"a\"\n")
        dir.resolve("src/app.mz").writeText(app)
    }

    /** Each warning of the JSON output: its code, location, and its fixes' titles with their edits' spans. */
    private fun warnings(out: String): Map<String, List<String>> {
        val json = Json.parseToJsonElement(out.substring(out.indexOf("{"))).jsonObject
        return json["diagnostics"]!!.jsonArray.map { it.jsonObject }.filter { it["severity"]!!.jsonPrimitive.content == "warning" }.associate { d ->
            val l = d["location"]!!.jsonObject
            val key = "${d["code"]!!.jsonPrimitive.content} ${l["file"]!!.jsonPrimitive.content}:${l["startLine"]!!.jsonPrimitive.content}"
            key to (d["fixes"]?.jsonArray.orEmpty().map { f ->
                val e = f.jsonObject["edits"]!!.jsonArray.single().jsonObject
                val s = e["start"]!!.jsonObject; val en = e["end"]!!.jsonObject
                "${f.jsonObject["title"]!!.jsonPrimitive.content} @${s["line"]!!.jsonPrimitive.content}:${s["col"]!!.jsonPrimitive.content}-${en["line"]!!.jsonPrimitive.content}:${en["col"]!!.jsonPrimitive.content}"
            } + d["hints"]?.jsonArray.orEmpty().map { "hint: " + it.jsonPrimitive.content })
        }
    }

    @Test
    fun `a warning's fixes are in json, the program's and another module's, fresh and replayed`() {
        project("use lib::{ one }\nuse std::abilities::compare::{ Eq }\nuse std::effects::log::{ Console }\n\nlet main = {} -> perform Console in one {}\n")
        repeat(2) { run ->
            val (code, json) = mez("check", "--json")
            assertEquals(0, code, json)
            val w = warnings(json)
            assertEquals(listOf("Remove `warn` from the `use` @1:33-1:39"), w["W0102 src/lib.mz:1"], "another module's, run $run: $w")
            assertEquals(listOf("Remove the `use` of `Eq` @2:1-2:36"), w["W0105 src/app.mz:2"], "the program's, run $run: $w")
            // A file written within the times' granularity of a check is read again: wait it out, so a replay is possible.
            Thread.sleep(2_100)
        }
    }

    @Test
    fun `a warning's hints are shown in text and json, fresh and replayed`() {
        project("use broken::{ fine, bad }\n\nlet main = {} -> fine + bad\n")
        repeat(2) { run ->
            val (_, text) = mez("check")
            assertTrue(Regex("warning\\[W0601][^\n]*\n(?:[^\n]*\n)*?  = hint: its error is reported in `broken`'s own file — the first at src/broken.mz:3:")
                .containsMatchIn(text), "run $run:\n$text")
            val w = warnings(mez("check", "--json").second)
            assertTrue(w["W0601 src/app.mz:1"].orEmpty().any { it.startsWith("hint: ") && "src/broken.mz:3:" in it }, "run $run: $w")
            Thread.sleep(2_100)
        }
    }
}
