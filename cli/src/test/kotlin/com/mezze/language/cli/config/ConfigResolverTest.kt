package com.mezze.language.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The configuration layer: merge + precedence (flag > env > Mezze.toml >
 * default), and one test per validation rule. Every rule test asserts the
 * problem names its key, its source and the bad value — the contract of a
 * config error — not just that "something failed".
 */
class ConfigResolverTest {

    @TempDir lateinit var dir: File

    private val home get() = File(dir, "userhome").apply { mkdirs() }

    private fun project(toml: String, vararg files: String): File {
        val root = File(dir, "proj").apply { mkdirs() }
        for (f in files.ifEmpty { arrayOf("src/app.mz") }) {
            File(root, f).apply { parentFile.mkdirs(); writeText("let main = {} -> {}\n") }
        }
        File(root, "Mezze.toml").writeText(toml.trimIndent() + "\n")
        return root
    }

    private fun resolve(
        toml: String?,
        env: Map<String, String> = emptyMap(),
        args: List<String> = emptyList(),
        vararg files: String,
    ): ConfigResolver.Resolution {
        val root = toml?.let { project(it, *files) }
        return ConfigResolver.resolve(ConfigResolver.Inputs(
            projectRoot = root,
            manifestText = root?.let { File(it, "Mezze.toml").readText() },
            env = env,
            flags = ConfigFlags.parse(args),
            cwd = dir,
            userHome = home,
        ))
    }

    private val base = """
        [package]
        name = "p"
        version = "0.1.0"

        [[app]]
        name = "server"
        path = "src/app.mz"
        entry = "main"
    """

    private fun ok(r: ConfigResolver.Resolution): EffectiveConfig {
        assertEquals(emptyList<ConfigProblem>(), r.problems)
        return r.config
    }

    /** The one problem a broken config produces, checked for key, source and value. */
    private fun only(r: ConfigResolver.Resolution, key: String, source: String, value: String?): ConfigProblem {
        assertEquals(1, r.problems.size, "expected exactly one problem, got:\n" + ConfigReport.render(r.problems, color = false))
        val p = r.problems.single()
        assertEquals(key, p.key, "key")
        assertEquals(source, p.source.label, "source")
        assertEquals(value, p.value, "value")
        return p
    }

    // ─── merge + precedence ───────────────────────────────────────────────

    @Test fun `zero config gives the built-in defaults`() {
        val c = ok(resolve(base))
        val app = c.apps.single()
        assertEquals(NativeBuild.QUICK, app.nativeBuild.value)
        assertEquals(Source.Default, app.nativeBuild.source)
        assertTrue(app.jvm.isEmpty(), "no JVM tuning by default")
        assertTrue(app.nativeOptions.isEmpty())
        assertTrue(app.engine.isEmpty())
        assertEquals(File(dir, "proj/.mez").absoluteFile, c.paths.store.value)
        assertEquals(File(dir, "proj/.build").absoluteFile, c.paths.out.value)
        assertEquals(File(home, ".mezze"), c.paths.home.value)
        assertEquals(File(home, ".mezze/cache"), c.paths.deps.value)
        listOf(c.paths.store, c.paths.out, c.paths.deps, c.paths.home).forEach { assertEquals(Source.Default, it.source) }
    }

    @Test fun `every app key is read with its line`() {
        val c = ok(resolve("""
            [package]
            name = "p"
            version = "0.1.0"

            [[app]]
            name   = "server"
            path   = "src/app.mz"
            entry  = "main"
            jvm    = ["-XX:+UseZGC", "-Xmx2g"]
            native = { build = "full", options = ["-march=native"] }
            engine = { "engine.Mode" = "latency" }
        """))
        val app = c.apps.single()
        assertEquals(Source.Toml(6), app.name.source)
        assertEquals(listOf("-XX:+UseZGC", "-Xmx2g"), app.jvm.map { it.value })
        assertEquals(Source.Toml(9), app.jvm.first().source)
        assertEquals(Sourced(NativeBuild.FULL, Source.Toml(10)), app.nativeBuild)
        assertEquals(listOf("-march=native"), app.nativeOptions.map { it.value })
        assertEquals(mapOf("engine.Mode" to "latency"), app.engine.mapValues { it.value.value })
        assertEquals(Source.Toml(11), app.engine.getValue("engine.Mode").source)
    }

    @Test fun `jvm options stack toml then env then flag so the later one wins`() {
        val c = ok(resolve(
            base.replace("entry = \"main\"", "entry = \"main\"\njvm = [\"-Xmx1g\"]"),
            env = mapOf("MEZZE_JAVA_OPTS" to "-Xmx2g  -Dx=1"),
            args = listOf("--jvm-opt=-Xmx3g", "--jvm-opt", "-Dy=2"),
        ))
        val jvm = c.apps.single().jvm
        assertEquals(listOf("-Xmx1g", "-Xmx2g", "-Dx=1", "-Xmx3g", "-Dy=2"), jvm.map { it.value })
        assertEquals(listOf("Mezze.toml:9", "env MEZZE_JAVA_OPTS", "env MEZZE_JAVA_OPTS", "flag --jvm-opt", "flag --jvm-opt"),
            jvm.map { it.source.label })
    }

    @Test fun `engine options - flag beats env beats toml, key by key`() {
        val c = ok(resolve(
            base.replace("entry = \"main\"", "entry = \"main\"\nengine = { \"engine.Mode\" = \"latency\", \"engine.A\" = \"t\" }"),
            env = mapOf("MEZZE_ENGINE_OPTS" to "engine.Mode=throughput, engine.B=e"),
            args = listOf("--engine-opt", "engine.Mode=default"),
        ))
        val app = c.apps.single()
        val e = app.engine
        assertEquals("default", e.getValue("engine.Mode").value)
        assertEquals(Source.Flag("--engine-opt"), e.getValue("engine.Mode").source)
        assertEquals("t", e.getValue("engine.A").value)
        assertEquals(Source.Env("MEZZE_ENGINE_OPTS"), e.getValue("engine.B").source)
        // A built app bakes the toml and flag layers apart, so the run-time env can sit between them.
        assertEquals(mapOf("engine.Mode" to "latency", "engine.A" to "t"), app.engineFromToml)
        assertEquals(mapOf("engine.Mode" to "default"), app.engineFromFlags)
    }

    @Test fun `native build - flag beats env beats toml beats default`() {
        val toml = base.replace("entry = \"main\"", "entry = \"main\"\nnative = { build = \"full\" }")
        fun build(r: ConfigResolver.Resolution) = ok(r).apps.single().nativeBuild
        assertEquals(Sourced(NativeBuild.FULL, Source.Toml(9)), build(resolve(toml)))
        assertEquals(Sourced(NativeBuild.QUICK, Source.Env("MEZZE_NATIVE_BUILD")),
            build(resolve(toml, env = mapOf("MEZZE_NATIVE_BUILD" to "quick"))))
        assertEquals(Sourced(NativeBuild.QUICK, Source.Flag("--native")), build(resolve(toml, args = listOf("--native=quick"))))
        assertEquals(Sourced(NativeBuild.FULL, Source.Flag("--native")),
            build(resolve(base, env = mapOf("MEZZE_NATIVE_BUILD" to "quick"), args = listOf("--native=quick", "--native=full"))))
    }

    @Test fun `native options stack toml then env then flag`() {
        val c = ok(resolve(
            base.replace("entry = \"main\"", "entry = \"main\"\nnative = { build = \"full\", options = [\"-H:A\"] }"),
            env = mapOf("MEZZE_NATIVE_OPTS" to "-H:B"),
            args = listOf("--native-opt=-H:C"),
        ))
        assertEquals(listOf("-H:A", "-H:B", "-H:C"), c.apps.single().nativeOptions.map { it.value })
    }

    @Test fun `paths - flag beats env beats toml beats default`() {
        val toml = base + "\n[paths]\nout = \"dist\"\nstore = \"cache/store\"\n"
        val fromToml = ok(resolve(toml))
        assertEquals(File(dir, "proj/dist").absoluteFile, fromToml.paths.out.value)
        assertEquals("Mezze.toml:11", fromToml.paths.out.source.label)
        assertEquals(File(dir, "proj/cache/store").absoluteFile, fromToml.paths.store.value)

        val env = mapOf("MEZZE_OUT_DIR" to File(dir, "envout").path)
        val fromEnv = ok(resolve(toml, env = env))
        assertEquals(File(dir, "envout").absoluteFile, fromEnv.paths.out.value)
        assertEquals(Source.Env("MEZZE_OUT_DIR"), fromEnv.paths.out.source)

        val fromFlag = ok(resolve(toml, env = env, args = listOf("--out-dir", "flagout")))
        // A relative flag path is relative to where the command runs.
        assertEquals(File(dir, "flagout").absoluteFile, fromFlag.paths.out.value)
        assertEquals(Source.Flag("--out-dir"), fromFlag.paths.out.source)
    }

    @Test fun `home moves the default deps dir with it and tilde expands`() {
        val c = ok(resolve(base + "\n[paths]\nhome = \"~/mz\"\n"))
        assertEquals(File(home, "mz"), c.paths.home.value)
        assertEquals(File(home, "mz/cache"), c.paths.deps.value)
        val d = ok(resolve(base, args = listOf("--deps-dir=${File(dir, "d").path}", "--mezze-home=${File(dir, "h").path}")))
        assertEquals(File(dir, "d"), d.paths.deps.value)
        assertEquals(File(dir, "h"), d.paths.home.value)
        assertEquals(Source.Env("MEZZE_HOME"), ok(resolve(base, env = mapOf("MEZZE_HOME" to File(dir, "h2").path))).paths.home.source)
        assertEquals(Source.Env("MEZZE_STORE_DIR"), ok(resolve(base, env = mapOf("MEZZE_STORE_DIR" to File(dir, "s").path))).paths.store.source)
        assertEquals(Source.Env("MEZZE_DEPS_DIR"), ok(resolve(base, env = mapOf("MEZZE_DEPS_DIR" to File(dir, "dd").path))).paths.deps.source)
    }

    @Test fun `app selection - --app picks, else the first`() {
        val two = base + """

            [[app]]
            name = "worker"
            path = "src/app.mz"
            entry = "main"
        """
        assertEquals("server", ok(resolve(two)).selectedApp?.name?.value)
        assertEquals("worker", ok(resolve(two, args = listOf("--app", "worker"))).selectedApp?.name?.value)
    }

    @Test fun `all problems are reported at once`() {
        val r = resolve("""
            [package]
            name = "p"
            version = "0.1.0"

            [[app]]
            name = "Bad Name"
            entyr = "main"
        """, env = mapOf("MEZZE_OUT_DIR" to ""))
        val keys = r.problems.map { it.key }.toSet()
        assertTrue(keys.containsAll(setOf("app.entyr", "name", "path", "entry", "MEZZE_OUT_DIR")), "got $keys")
    }

    // ─── one test per rule ────────────────────────────────────────────────

    @Test fun `missing required key - name`() {
        val p = only(resolve(base.replace("name = \"server\"\n", "")), "name", "Mezze.toml:5", null)
        assertTrue(p.message.contains("required"), p.message)
        assertEquals("add `name = \"server\"`", p.fix)
    }

    @Test fun `missing required key - path has no default`() {
        val p = only(resolve(base.replace("path = \"src/app.mz\"\n", "")), "path", "Mezze.toml:5", null)
        assertTrue(p.message.contains("no default"), p.message)
    }

    @Test fun `missing required key - entry has no default`() {
        val p = only(resolve(base.replace("entry = \"main\"\n", "")), "entry", "Mezze.toml:5", null)
        assertEquals("add `entry = \"main\"`", p.fix)
    }

    @Test fun `empty string`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"\"")), "entry", "Mezze.toml:8", "\"\"")
        assertEquals("is empty", p.message)
    }

    @Test fun `whitespace-only string`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"   \"")), "entry", "Mezze.toml:8", "\"   \"")
        assertEquals("is only whitespace", p.message)
    }

    @Test fun `leading or trailing whitespace is an error, never trimmed`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main \"")), "entry", "Mezze.toml:8", "\"main \"")
        assertTrue(p.message.contains("not trimmed"), p.message)
        assertEquals("entry = \"main\"", p.fix)
    }

    @Test fun `invalid app name suggests a valid one`() {
        val p = only(resolve(base.replace("name = \"server\"", "name = \"server new\"")), "name", "Mezze.toml:6", "\"server new\"")
        assertEquals("name = \"server-new\"", p.fix)
    }

    @Test fun `an app name ending in a separator is refused, naming the rule`() {
        val p = only(resolve(base.replace("name = \"server\"", "name = \"server-\"")), "name", "Mezze.toml:6", "\"server-\"")
        assertTrue(p.message.startsWith("must end with a letter or digit"), p.message)
        assertEquals("name = \"server\"", p.fix)
    }

    @Test fun `two app names that differ only by - and _ are one name`() {
        val toml = base.replace("name = \"server\"", "name = \"my-app\"") +
            "\n[[app]]\nname = \"my_app\"\npath = \"src/app.mz\"\nentry = \"main\"\n"
        val p = only(resolve(toml), "name", "Mezze.toml:11", "\"my_app\"")
        assertEquals("is the same name as \"my-app\" at Mezze.toml:6 (`-` and `_` count as one)", p.message)
    }

    @Test fun `duplicate app names`() {
        val p = only(resolve(base + "\n[[app]]\nname = \"server\"\npath = \"src/app.mz\"\nentry = \"main\"\n"),
            "name", "Mezze.toml:11", "\"server\"")
        assertTrue(p.message.contains("Mezze.toml:6"), "names the first one: ${p.message}")
    }

    @Test fun `path that does not exist gets a did-you-mean`() {
        val p = only(resolve(base.replace("src/app.mz", "src/ap.mz")), "path", "Mezze.toml:7", "\"src/ap.mz\"")
        assertTrue(p.message.contains("does not exist"), p.message)
        assertEquals("did you mean path = \"src/app.mz\"?", p.fix)
    }

    @Test fun `path that is not a mz file`() {
        val p = only(resolve(base.replace("src/app.mz", "src/app.txt")), "path", "Mezze.toml:7", "\"src/app.txt\"")
        assertEquals("is not a .mz file", p.message)
        assertEquals("did you mean path = \"src/app.mz\"?", p.fix)
    }

    @Test fun `entry that is not an identifier`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"my-main\"")), "entry", "Mezze.toml:8", "\"my-main\"")
        assertTrue(p.message.contains("not a function name"), p.message)
    }

    @Test fun `a native build other than quick or full gets a did-you-mean`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\nnative = { build = \"ful\" }")),
            "native.build", "Mezze.toml:9", "\"ful\"")
        assertEquals("did you mean `native = { build = \"full\" }`?", p.fix)
        assertTrue(p.message.contains("\"quick\"") && p.message.contains("\"full\""), p.message)
    }

    @Test fun `a bad --native or MEZZE_NATIVE_BUILD value is reported once, with a did-you-mean`() {
        val f = only(resolve(base, args = listOf("--native=quik")), "--native", "flag --native", "\"quik\"")
        assertEquals("did you mean `--native=quick`?", f.fix)
        val e = only(resolve(base, env = mapOf("MEZZE_NATIVE_BUILD" to "fll")), "MEZZE_NATIVE_BUILD", "env MEZZE_NATIVE_BUILD", "\"fll\"")
        assertEquals("did you mean `MEZZE_NATIVE_BUILD=full`?", e.fix)
    }

    @Test fun `the old level key is not a native setting`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\nnative = { level = 2 }")),
            "app.native.level", "Mezze.toml:9", null)
        assertEquals("unknown key `level` in [app.native]", p.message)
        assertEquals("known keys: build, options", p.fix)
    }

    @Test fun `native options with a quick build are an error that says they need full`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\nnative = { options = [\"-march=native\"] }")),
            "native.options", "Mezze.toml:9", "-march=native")
        assertEquals("native options need build = \"full\": a quick build does not run native-image", p.message)
        // …and --native=full makes the same file valid.
        ok(resolve(base.replace("entry = \"main\"", "entry = \"main\"\nnative = { options = [\"-march=native\"] }"), args = listOf("--native=full")))
    }

    @Test fun `empty option string in jvm`() {
        only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\njvm = [\"-Xmx2g\", \"\"]")), "jvm", "Mezze.toml:9", "\"\"")
    }

    @Test fun `empty option string in native options`() {
        only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\nnative = { build = \"full\", options = [\"\"] }")),
            "native.options", "Mezze.toml:9", "\"\"")
    }

    @Test fun `empty value in engine`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\nengine = { \"engine.Mode\" = \"\" }")),
            "engine \"engine.Mode\"", "Mezze.toml:9", "\"\"")
        assertEquals("is empty", p.message)
    }

    @Test fun `two options in one jvm string`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\njvm = [\"-Xmx2g -XX:+UseZGC\"]")),
            "jvm", "Mezze.toml:9", "\"-Xmx2g -XX:+UseZGC\"")
        assertEquals("write one option per string: [\"-Xmx2g\", \"-XX:+UseZGC\"]", p.fix)
    }

    @Test fun `unknown key gets a did-you-mean`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\nentyr = \"x\"")), "app.entyr", "Mezze.toml:9", null)
        assertEquals("did you mean `entry`?", p.fix)
    }

    @Test fun `unknown top-level section`() {
        val p = only(resolve(base + "\n[pathz]\nout = \"x\"\n"), "pathz", "Mezze.toml:10", null)
        assertEquals("did you mean `paths`?", p.fix)
    }

    @Test fun `unknown key in paths`() {
        val p = only(resolve(base + "\n[paths]\nouts = \"x\"\n"), "paths.outs", "Mezze.toml:11", null)
        assertEquals("did you mean `out`?", p.fix)
    }

    @Test fun `the removed build section points at paths out`() {
        val p = only(resolve(base + "\n[build]\nout = \"dist\"\n"), "build", "Mezze.toml:10", null)
        assertEquals("`[build] out` moved to `[paths] out`", p.fix)
    }

    @Test fun `empty paths value`() {
        only(resolve(base + "\n[paths]\nout = \"\"\n"), "paths.out", "Mezze.toml:11", "\"\"")
    }

    @Test fun `paths value that cannot be created`() {
        val blocker = File(dir, "file").apply { writeText("x") }
        val p = only(resolve(base + "\n[paths]\nout = \"${File(blocker, "sub").path}\"\n"), "paths.out", "Mezze.toml:11",
            "\"${File(blocker, "sub").path}\"")
        assertTrue(p.message.contains("is a file"), p.message)
    }

    @Test fun `paths value that is not writable`() {
        val ro = File(dir, "ro").apply { mkdirs(); setWritable(false) }
        try {
            if (ro.canWrite()) return // running as root: permissions are not enforced
            val p = only(resolve(base, env = mapOf("MEZZE_DEPS_DIR" to ro.path)), "paths.deps", "env MEZZE_DEPS_DIR", "\"${ro.path}\"")
            assertTrue(p.message.contains("not writable"), p.message)
        } finally { ro.setWritable(true) }
    }

    @Test fun `empty --app flag`() {
        val p = only(resolve(base, args = listOf("--app=")), "--app", "flag --app", "\"\"")
        assertEquals("is empty", p.message)
    }

    @Test fun `--app naming no app gets a did-you-mean`() {
        val p = only(resolve(base, args = listOf("--app", "sever")), "--app", "flag --app", "\"sever\"")
        assertEquals("did you mean `--app server`?", p.fix)
    }

    @Test fun `value flag without a value`() {
        only(resolve(base, args = listOf("--out-dir")), "--out-dir", "flag --out-dir", null)
    }

    @Test fun `blank env var is an error`() {
        val p = only(resolve(base, env = mapOf("MEZZE_HOME" to "")), "MEZZE_HOME", "env MEZZE_HOME", "\"\"")
        assertEquals("is set but empty", p.message)
    }

    @Test fun `whitespace-only env var is an error`() {
        only(resolve(base, env = mapOf("MEZZE_JAVA_OPTS" to "  ")), "MEZZE_JAVA_OPTS", "env MEZZE_JAVA_OPTS", "\"  \"")
    }

    @Test fun `malformed MEZZE_ENGINE_OPTS entry`() {
        val p = only(resolve(base, env = mapOf("MEZZE_ENGINE_OPTS" to "engine.Mode")), "MEZZE_ENGINE_OPTS", "env MEZZE_ENGINE_OPTS", "\"engine.Mode\"")
        assertEquals("is not `option=value`", p.message)
    }

    @Test fun `malformed engine option name`() {
        val p = only(resolve(base, args = listOf("--engine-opt", "Mode=latency")), "engine", "flag --engine-opt", "\"Mode\"")
        assertTrue(p.message.contains("not an engine option name"), p.message)
    }

    @Test fun `the renamed MEZZE_CACHE_DIR is an error naming MEZZE_STORE_DIR`() {
        val p = only(resolve(base, env = mapOf("MEZZE_CACHE_DIR" to "/x")), "MEZZE_CACHE_DIR", "env MEZZE_CACHE_DIR", "\"/x\"")
        assertTrue(p.fix!!.contains("MEZZE_STORE_DIR"), p.fix)
    }

    @Test fun `the renamed --out flag names --out-dir`() {
        val p = only(resolve(base, args = listOf("--out", "dist")), "--out", "flag --out", null)
        assertTrue(p.fix!!.contains("--out-dir"), p.fix)
    }

    @Test fun `a non-string value has a typed error`() {
        val p = only(resolve(base.replace("entry = \"main\"", "entry = \"main\"\njvm = \"-Xmx2g\"")), "jvm", "Mezze.toml:9", "\"-Xmx2g\"")
        assertTrue(p.message.contains("array of strings"), p.message)
    }

    @Test fun `invalid TOML is one located problem`() {
        val r = resolve("[package\nname = 1\n")
        assertEquals(1, r.problems.size)
        assertTrue(r.problems.single().message.startsWith("not valid TOML"), r.problems.single().message)
    }

    @Test fun `no project still validates env and flags`() {
        val r = resolve(null, env = mapOf("MEZZE_OUT_DIR" to ""))
        assertNull(r.config.projectRoot)
        only(r, "MEZZE_OUT_DIR", "env MEZZE_OUT_DIR", "\"\"")
    }
}
