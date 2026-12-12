package com.mezze.language.cli.config

import com.mezze.language.cli.MezzeCliError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `mez config`, `mez config --app`, `mez config explain`, and the problem report. */
class ConfigCommandTest {

    @TempDir lateinit var dir: File

    private fun config(env: Map<String, String> = emptyMap(), args: List<String> = emptyList()): EffectiveConfig {
        val root = File(dir, "proj").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/a.mz").writeText("let main = {} -> {}\n")
        File(root, "Mezze.toml").writeText("""
            [package]
            name = "p"
            version = "0.1.0"

            [paths]
            out = "dist"

            [[app]]
            name = "server"
            path = "src/a.mz"
            entry = "main"
            jvm = ["-XX:+UseZGC"]
            native = { build = "full" }
            engine = { "engine.Mode" = "latency" }

            [[app]]
            name = "worker"
            path = "src/a.mz"
            entry = "main"
        """.trimIndent())
        return ConfigResolver.resolveOrThrow(ConfigResolver.Inputs(
            root, File(root, "Mezze.toml").readText(), env, ConfigFlags.parse(args), dir, File(dir, "home"),
        ))
    }

    private fun run(config: EffectiveConfig, vararg args: String): String {
        val out = StringBuilder()
        ConfigCommand.execute(args.toList(), config) { out.append(it).append('\n') }
        return out.toString()
    }

    /** The row for [key] in the block that starts with [section]. */
    private fun row(text: String, section: String, key: String): String {
        val block = text.substringAfter(section + "\n").substringBefore("\n\n")
        return block.lines().first { it.trimStart().startsWith("$key ") }.trim().replace(Regex("\\s+"), " ")
    }

    @Test fun `every setting is shown with its source`() {
        val text = run(config(env = mapOf("MEZZE_JAVA_OPTS" to "-Xmx2g"), args = listOf("--engine-opt", "engine.Mode=throughput")))
        assertEquals("out ${File(dir, "proj/dist").path} Mezze.toml:6", row(text, "[paths]", "out"))
        assertEquals("store ${File(dir, "proj/.mez").path} default", row(text, "[paths]", "store"))
        assertEquals("entry main Mezze.toml:11", row(text, "[[app]] server", "entry"))
        assertEquals("jvm -XX:+UseZGC Mezze.toml:12", row(text, "[[app]] server", "jvm"))
        assertTrue(text.contains("-Xmx2g") && text.contains("env MEZZE_JAVA_OPTS"), text)
        assertEquals("native.build full Mezze.toml:13", row(text, "[[app]] server", "native.build"))
        assertEquals("engine engine.Mode=throughput flag --engine-opt", row(text, "[[app]] server", "engine"))
        assertEquals("native.build quick default", row(text, "[[app]] worker", "native.build"))
        assertEquals("native.options (none) default", row(text, "[[app]] worker", "native.options"))
    }

    @Test fun `--app shows only that app`() {
        val c = config(args = listOf("--app", "worker"))
        val text = run(c)
        assertTrue(text.contains("[[app]] worker"), text)
        assertFalse(text.contains("[[app]] server"), text)
        assertTrue(text.contains("[paths]"), "project settings still shown: $text")
    }

    @Test fun `explain gives what, default and example`() {
        val text = run(config(), "explain", "native.build")
        assertTrue(text.startsWith("native.build"), text)
        assertTrue(text.contains("default  quick"), text)
        assertTrue(text.contains("example  native = { build = \"full\" }"), text)
        assertTrue(text.contains("--native=full"), text)
        assertTrue(text.contains("MEZZE_NATIVE_BUILD=full"), text)
        assertTrue(text.contains("same speed"), "the explanation says both run at the same speed: $text")
    }

    @Test fun `explain says required for a key without a default`() {
        assertTrue(run(config(), "explain", "entry").contains("default  required"))
        assertTrue(run(config(), "explain", "path").contains("default  required"))
    }

    @Test fun `explain accepts the paths short form`() {
        assertTrue(run(config(), "explain", "out").startsWith("paths.out"))
    }

    @Test fun `explain an unknown key suggests one`() {
        val e = assertThrows(MezzeCliError::class.java) { run(config(), "explain", "native.biuld") }
        assertTrue(e.hint!!.contains("did you mean `native.build`?"), e.hint)
    }

    @Test fun `the problem report names source, key and value and has a fix`() {
        val text = ConfigReport.render(listOf(
            ConfigProblem("name", Source.Toml(9), "\"server new\"", "is not a valid app name", "name = \"server-new\"", "[[app]] \"server new\""),
            ConfigProblem("MEZZE_OUT_DIR", Source.Env("MEZZE_OUT_DIR"), "\"\"", "is set but empty", "unset it"),
        ), color = false)
        assertEquals("""
            ✗ 2 problems in the configuration — nothing was run

              Mezze.toml:9  [[app]] "server new" › name = "server new"
                is not a valid app name
                fix: name = "server-new"

              env MEZZE_OUT_DIR = ""
                is set but empty
                fix: unset it
        """.trimIndent(), text)
    }
}
