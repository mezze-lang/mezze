package com.mezze.language.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The `mez` tool's own runtime options: `[tool] options` < MEZZE_TOOL_OPTS <
 * `--tool-opt`, validated like every other key (each problem names its key,
 * source and value), shown by `mez config`, applied by a native mez re-running
 * itself only when it must — and the heap default the binary is built with.
 */
class ToolOptionsTest {

    @TempDir lateinit var dir: File

    private fun project(extra: String = ""): File {
        val root = File(dir, "proj").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/app.mz").writeText("let main = {} -> {}\n")
        File(root, "Mezze.toml").writeText("""
            |[package]
            |name = "p"
            |version = "0.1.0"
            |
            |[[app]]
            |name = "server"
            |path = "src/app.mz"
            |entry = "main"
            |$extra
        """.trimMargin() + "\n")
        return root
    }

    private fun resolve(extra: String = "", env: Map<String, String> = emptyMap(), args: List<String> = emptyList()): ConfigResolver.Resolution {
        val root = project(extra)
        return ConfigResolver.resolve(ConfigResolver.Inputs(
            root, File(root, "Mezze.toml").readText(), env, ConfigFlags.parse(args), dir, File(dir, "home"),
        ))
    }

    private fun only(r: ConfigResolver.Resolution, key: String, source: String, value: String?): ConfigProblem {
        assertEquals(1, r.problems.size, ConfigReport.render(r.problems, color = false))
        val p = r.problems.single()
        assertEquals(key, p.key); assertEquals(source, p.source.label); assertEquals(value, p.value)
        return p
    }

    // ─── layers ───────────────────────────────────────────────────────────

    @Test fun `no tool options by default`() {
        val r = resolve()
        assertEquals(emptyList<ConfigProblem>(), r.problems)
        assertEquals(emptyList<Sourced<String>>(), r.config.toolOptions)
    }

    @Test fun `Mezze toml, then env, then flag - lowest first, so the later one wins`() {
        val r = resolve(
            "\n[tool]\noptions = [\"-Xms1g\", \"-XX:+PrintGC\"]",
            env = mapOf("MEZZE_TOOL_OPTS" to "-Xms2g  -Dk=v"),
            args = listOf("check", "--tool-opt", "-Xms3g", "--tool-opt=-Xmx4g"),
        )
        assertEquals(emptyList<ConfigProblem>(), r.problems)
        assertEquals(
            listOf("-Xms1g" to "Mezze.toml:11", "-XX:+PrintGC" to "Mezze.toml:11",
                "-Xms2g" to "env MEZZE_TOOL_OPTS", "-Dk=v" to "env MEZZE_TOOL_OPTS",
                "-Xms3g" to "flag --tool-opt", "-Xmx4g" to "flag --tool-opt"),
            r.config.toolOptions.map { it.value to it.source.label },
        )
    }

    @Test fun `--tool-opt is taken out of the command's arguments`() {
        val flags = ConfigFlags.parse(listOf("check", "--tool-opt", "-Xms1g", "--quiet"))
        assertEquals(listOf("check", "--quiet"), flags.rest)
        assertEquals(listOf("-Xms1g"), flags.toolOpts.map { it.value })
    }

    @Test fun `tool options are kept apart from an app's jvm options`() {
        val r = resolve("jvm = [\"-Xmx2g\"]\n\n[tool]\noptions = [\"-Xms1g\"]", env = mapOf("MEZZE_JAVA_OPTS" to "-Dapp=1"))
        assertEquals(listOf("-Xms1g"), r.config.toolOptions.map { it.value })
        assertEquals(listOf("-Xmx2g", "-Dapp=1"), r.config.apps.single().jvm.map { it.value })
    }

    // ─── validation ───────────────────────────────────────────────────────

    @Test fun `a size that is not a size`() {
        val p = only(resolve("\n[tool]\noptions = [\"-Xms1gb\"]"), "tool.options", "Mezze.toml:11", "\"-Xms1gb\"")
        assertEquals("-Xms1g", p.fix)
    }

    @Test fun `two options in one string`() {
        val p = only(resolve("\n[tool]\noptions = [\"-Xms1g -Xmx2g\"]"), "tool.options", "Mezze.toml:11", "\"-Xms1g -Xmx2g\"")
        assertTrue(p.fix!!.contains("\"-Xms1g\", \"-Xmx2g\""), p.fix)
    }

    @Test fun `an option a native mez does not take is refused, pointing apps at jvm`() {
        val p = only(resolve(args = listOf("--tool-opt=-verbose:gc")), "--tool-opt", "flag --tool-opt", "\"-verbose:gc\"")
        assertTrue(p.fix!!.contains("jvm"), p.fix)
    }

    @Test fun `a malformed -XX option`() {
        only(resolve(env = mapOf("MEZZE_TOOL_OPTS" to "-XX:PrintGC")), "MEZZE_TOOL_OPTS", "env MEZZE_TOOL_OPTS", "\"-XX:PrintGC\"")
    }

    @Test fun `options must be an array of strings`() {
        only(resolve("\n[tool]\noptions = \"-Xms1g\""), "tool.options", "Mezze.toml:11", "\"-Xms1g\"")
    }

    @Test fun `an empty MEZZE_TOOL_OPTS is an error, not nothing`() {
        only(resolve(env = mapOf("MEZZE_TOOL_OPTS" to "")), "MEZZE_TOOL_OPTS", "env MEZZE_TOOL_OPTS", "\"\"")
    }

    @Test fun `an unknown key in tool gets a did-you-mean`() {
        val p = only(resolve("\n[tool]\noptoins = [\"-Xms1g\"]"), "tool.optoins", "Mezze.toml:11", null)
        assertEquals("did you mean `options`?", p.fix)
    }

    @Test fun `every problem is reported at once`() {
        val r = resolve("\n[tool]\noptions = [\"-Xms\", \"-Q\"]", env = mapOf("MEZZE_TOOL_OPTS" to "-XX:"))
        assertEquals(listOf("Mezze.toml:11", "Mezze.toml:11", "env MEZZE_TOOL_OPTS"), r.problems.map { it.source.label })
    }

    @Test fun `the strict manifest decode accepts a tool table`() {
        val root = project("\n[tool]\noptions = [\"-Xms1g\"]")
        val m = com.akuleshov7.ktoml.Toml.decodeFromString(
            com.mezze.language.cli.`package`.MezzeToml.serializer(), File(root, "Mezze.toml").readText())
        assertEquals(listOf("-Xms1g"), m.tool?.options)
    }

    // ─── fmt / lsp: only [tool] is read ───────────────────────────────────

    @Test fun `a command without configuration reads only the tool layer, and judges only it`() {
        // An unknown key elsewhere is not fmt's to report; a broken tool option is.
        val root = project("bogus = 1\n\n[tool]\noptions = [\"-Xms1g\"]")
        val (opts, rest) = ToolOptions.resolveAlone(root, mapOf("MEZZE_TOOL_OPTS" to "-Xmx2g"),
            listOf("--check", "--tool-opt=-Xmn256m", "src", "--", "--tool-opt=-x"))
        assertEquals(listOf("-Xms1g", "-Xmx2g", "-Xmn256m"), opts.map { it.value })
        assertEquals(listOf("--check", "src", "--", "--tool-opt=-x"), rest)

        val bad = project("\n[tool]\noptions = [\"-Xms1q\"]")
        val e = assertThrows(ConfigError::class.java) { ToolOptions.resolveAlone(bad, emptyMap(), emptyList()) }
        assertEquals(listOf("tool.options"), e.problems.map { it.key })
    }

    // ─── re-running ───────────────────────────────────────────────────────

    @Test fun `a native mez re-runs itself only when it must`() {
        val opts = listOf("-Xms1g")
        assertEquals(ToolOptions.Plan.Reexec(opts), ToolOptions.planReexec(opts, true, null, listOf("check")))
        // Nothing to apply, not a native image, already the re-run, or given directly: in place.
        assertEquals(ToolOptions.Plan.RunInPlace, ToolOptions.planReexec(emptyList(), true, null, listOf("check")))
        assertEquals(ToolOptions.Plan.RunInPlace, ToolOptions.planReexec(opts, false, null, listOf("check")))
        assertEquals(ToolOptions.Plan.RunInPlace, ToolOptions.planReexec(opts, true, "-Xms1g", listOf("check")))
        assertEquals(ToolOptions.Plan.RunInPlace, ToolOptions.planReexec(opts, true, null, listOf("-Xms1g", "check")))
        // A marker for OTHER options (the env changed under a long-lived parent) does not stop it.
        assertEquals(ToolOptions.Plan.Reexec(opts), ToolOptions.planReexec(opts, true, "-Xms2g", listOf("check")))
    }

    // ─── mez config ───────────────────────────────────────────────────────

    @Test fun `mez config shows the tool options with their sources, and the built-in heap when there are none`() {
        val with = resolve("\n[tool]\noptions = [\"-Xms1g\"]", args = listOf("--tool-opt=-Xmx2g")).config
        val text = ConfigCommand.render(with, null)
        val tool = text.substringAfter("[tool]\n").substringBefore("\n\n")
        assertTrue(Regex("options\\s+-Xms1g\\s+Mezze.toml:11").containsMatchIn(tool), text)
        assertTrue(Regex("-Xmx2g\\s+flag --tool-opt").containsMatchIn(tool), text)

        val none = ConfigCommand.render(resolve().config, null)
        assertTrue(none.contains("young generation of up to ${ToolOptions.BUILT_IN_YOUNG}"), none)
    }

    @Test fun `mez config explain tool`() {
        val text = ConfigCommand.explain("tool")
        assertTrue(text.startsWith("tool.options"), text)
        assertTrue("MEZZE_TOOL_OPTS" in text && "--tool-opt" in text, text)
    }

    // ─── the built-in default ─────────────────────────────────────────────

    @Test fun `the native mez is built with the heap policy mez config reports, and only mez`() {
        val flags = javaClass.classLoader.getResource("META-INF/mezze/native-image-flags.txt")!!.readText()
        val cliOnly = flags.substringAfter("[cli-only-flags]").substringBefore("\n[")
        assertTrue(cliOnly.lines().any { it.trim() == "-R:MaxNewSize=${ToolOptions.BUILT_IN_YOUNG_BYTES}" }, cliOnly)
        assertEquals(512L * 1024 * 1024, ToolOptions.BUILT_IN_YOUNG_BYTES)
        // No minimum heap: measured, it lengthened collections and saved nothing (see ToolOptions).
        assertTrue(flags.lines().none { it.trim().startsWith("-R:MinHeapSize") }, flags)
        // A user's app is never built with the CLI's policy.
        val common = flags.substringAfter("[common]").substringBefore("\n[")
        assertTrue(common.lines().none { it.contains("MaxNewSize") }, common)
    }
}
