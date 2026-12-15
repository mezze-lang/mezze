package com.mezze.language.cli.commands

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import kotlin.io.path.writeText

/**
 * A program reads the same under `mez check` as under the typechecker's tests.
 *
 * `mez check` reads the precompiled stdlib; a `:typechecker` test JVM has none and checks the stdlib from
 * source. The two knew different stdlibs: the snapshot names every stdlib module's effects and abilities,
 * and from source only those of the modules something had checked were known. So `return { val = a }`
 * offered `Return`'s operation under `mez check` and not in a test, and `Return.return` with no import was
 * V0505 (an effect not imported) under one and V0702 (an undefined variable) under the other — and no test
 * of the typechecker could reproduce what the CLI said.
 *
 * Each program here is checked by `mez check --json` and, in a JVM with no snapshot on its class path, by
 * the call the typechecker's tests make ([SourceModeCheck]); the diagnostics must be the same.
 */
class CheckScopeParityTest {
    @TempDir lateinit var dir: Path

    private val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    private fun run(cp: String, vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", cp) + args)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = dir.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "the check did not finish")
        return process.exitValue() to output
    }

    /** This JVM's class path, without what carries the precompiled stdlib: what a `:typechecker` test reads. */
    private val sourceOnlyClassPath: String by lazy {
        val carriers = listOf("META-INF/mezze/stdlib-snapshot.cbor", "stdlib.sqlite")
        System.getProperty("java.class.path").split(File.pathSeparator).filter { entry ->
            val f = File(entry)
            when {
                f.isDirectory -> carriers.none { File(f, it).exists() }
                f.isFile && entry.endsWith(".jar") -> JarFile(f).use { jar -> carriers.none { jar.getJarEntry(it) != null } }
                else -> true
            }
        }.joinToString(File.pathSeparator)
    }

    /** The JSON object [out] ends with, after whatever the JVM logged first. */
    private fun Json.objectAfterLog(out: String): JsonObject =
        parseToJsonElement(if (out.startsWith("{")) out else out.substring(out.indexOf("\n{") + 1)).jsonObject

    private fun key(o: JsonObject, line: String?, col: String?) =
        "${o["code"]?.jsonPrimitive?.contentOrNull} $line:$col ${o["message"]!!.jsonPrimitive.content}"

    private fun cli(file: String): List<String> {
        val (_, out) = run(System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check", "--json", file)
        return Json.objectAfterLog(out)["diagnostics"]!!.jsonArray.map { d ->
            val o = d.jsonObject
            val l = o["location"]?.jsonObject
            key(o, l?.get("startLine")?.jsonPrimitive?.content, l?.get("startCol")?.jsonPrimitive?.content)
        }.sorted()
    }

    private fun test(file: String): List<String> {
        // Where the stdlib's sources are read from, as `:typechecker:test` sets it: the repository root.
        val repo = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").exists() }
        val (code, out) = run(sourceOnlyClassPath, "-Dmezze.project.root=$repo", SourceModeCheck::class.java.name, dir.resolve(file).toString())
        assertEquals(0, code, out)
        val o = Json.objectAfterLog(out)
        assertFalse(o["snapshot"]!!.jsonPrimitive.boolean, "the test-side check must read the stdlib from source: $out")
        return o["diagnostics"]!!.jsonArray.map { d ->
            val e = d.jsonObject
            key(e, e["line"]?.jsonPrimitive?.contentOrNull, e["col"]?.jsonPrimitive?.contentOrNull)
        }.sorted()
    }

    @Test
    fun `mez check and the typechecker's tests see the same stdlib`() {
        val programs = mapOf(
            // An operation of a stdlib effect, which a module also exports as a function.
            "ret.mz" to "let f = { a: Int } -> return { val = a }\n",
            // A stdlib effect written with no import.
            "eff.mz" to "let f = {} -> Return.return { val = 1 }\n",
            // A stdlib function with no import, whose module declares an effect.
            "warn.mz" to "let f = {} -> warn { msg = \"x\" }\n",
            // An operation of an ability of a stdlib module the prelude does not import.
            "ability.mz" to "let f = { x: Int } -> to_json_str { it = x }\n",
            // A stdlib effect used as a value.
            "value.mz" to "let f = {} -> HttpServer\n",
        )
        for ((name, source) in programs) dir.resolve(name).writeText(source)
        for (name in programs.keys) {
            val viaCli = cli(name)
            assertTrue(viaCli.isNotEmpty(), "$name: each program here fails, and says why")
            assertEquals(viaCli, test(name), "$name: `mez check` (left) and the typechecker's tests (right) disagree")
        }
    }
}
