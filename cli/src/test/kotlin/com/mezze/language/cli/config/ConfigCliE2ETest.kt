package com.mezze.language.cli.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `mez` end to end, as a separate process — the way a user runs it: the
 * up-front validation in `main`, `[paths] out` / `--out-dir`, and the app's JVM
 * options reaching the generated launcher.
 *
 * The build packs the app into a copy of `mezze-runtime.jar`; these tests give
 * it a stand-in (any valid zip) under a throwaway MEZZE_HOME, because what they
 * check is what `mez build` WRITES, not that the jar runs.
 */
class ConfigCliE2ETest {

    @TempDir lateinit var dir: File

    private val home by lazy {
        File(dir, "home").also { h ->
            File(h, "lib").mkdirs()
            ZipOutputStream(File(h, "lib/mezze-runtime.jar").outputStream()).use { z ->
                z.putNextEntry(ZipEntry("placeholder.txt")); z.write("x".toByteArray()); z.closeEntry()
            }
        }
    }

    private fun project(appKeys: String, extra: String = ""): File {
        val root = File(dir, "proj").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/app.mz").writeText("let main = {} -> {}\n")
        File(root, "Mezze.toml").writeText(
            "[package]\nname = \"demo\"\nversion = \"0.1.0\"\n\n[[app]]\n$appKeys\n$extra",
        )
        return root
    }

    private data class Run(val code: Int, val out: String)

    private fun mez(root: File, vararg args: String, env: Map<String, String> = emptyMap()): Run {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val pb = ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(root)
            .redirectErrorStream(true)
        for (k in listOf("MEZZE_JAVA_OPTS", "MEZZE_NATIVE_OPTS", "MEZZE_NATIVE_BUILD", "MEZZE_ENGINE_OPTS", "MEZZE_STORE_DIR",
                "MEZZE_OUT_DIR", "MEZZE_DEPS_DIR", "MEZZE_CACHE_DIR")) pb.environment().remove(k)
        pb.environment()["MEZZE_HOME"] = home.path
        pb.environment().putAll(env)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(5, TimeUnit.MINUTES), "mez ${args.joinToString(" ")} did not finish:\n$out")
        return Run(p.exitValue(), out)
    }

    private val app = "name = \"demo\"\npath = \"src/app.mz\"\nentry = \"main\""

    @Test
    fun `build writes the app jvm options into the launcher, in paths out`() {
        val root = project(app + "\njvm = [\"-XX:+UseZGC\", \"-Xmx2g\"]", extra = "\n[paths]\nout = \"dist\"\n")
        val r = mez(root, "build", "--jvm-opt=-Dfrom.flag=1")
        assertEquals(0, r.code, r.out)
        val launcher = File(root, "dist/demo")
        assertTrue(launcher.isFile, "launcher in [paths] out = \"dist\":\n${r.out}")
        assertFalse(File(root, ".build").exists(), "nothing in the default out dir")
        val text = launcher.readText()
        assertTrue(text.contains("TOML_OPTS='-XX:+UseZGC -Xmx2g'"), text)
        assertTrue(text.contains("FLAG_OPTS='-Dfrom.flag=1'"), text)
        assertTrue(text.contains("\${MEZZE_JAVA_OPTS:-}"), "the env var is read at launch, appended:\n$text")
        assertFalse(File(root, "dist/demo.jsa").exists(), "no CDS archive")
        assertTrue(File(root, "dist/demo.bat").readText().contains("-XX:+UseZGC -Xmx2g %MEZZE_JAVA_OPTS% -Dfrom.flag=1"))
    }

    @Test
    fun `--out-dir beats paths out`() {
        val root = project(app, extra = "\n[paths]\nout = \"dist\"\n")
        val elsewhere = File(dir, "elsewhere")
        val r = mez(root, "build", "--out-dir", elsewhere.path)
        assertEquals(0, r.code, r.out)
        assertTrue(File(elsewhere, "demo").isFile, r.out)
        assertTrue(File(elsewhere, "demo.jar").isFile, r.out)
        assertFalse(File(root, "dist").exists(), "the flag wins over [paths] out")
    }

    @Test
    fun `MEZZE_OUT_DIR beats paths out`() {
        val root = project(app, extra = "\n[paths]\nout = \"dist\"\n")
        val r = mez(root, "build", env = mapOf("MEZZE_OUT_DIR" to File(dir, "envout").path))
        assertEquals(0, r.code, r.out)
        assertTrue(File(dir, "envout/demo").isFile, r.out)
    }

    @Test
    fun `a missing entry is a config error, reported before any work`() {
        val root = project("name = \"demo\"\npath = \"src/app.mz\"")
        val r = mez(root, "build")
        assertNotEquals(0, r.code, r.out)
        assertTrue(r.out.contains("Mezze.toml:5") && r.out.contains("entry") && r.out.contains("required"), r.out)
        assertTrue(r.out.contains("add `entry = \"main\"`"), r.out)
        assertFalse(File(root, ".build").exists(), "nothing was built")
        assertFalse(File(root, ".mez").exists(), "nothing was compiled")
    }

    @Test
    fun `a missing path is a config error, and so is a path that does not exist`() {
        val missing = mez(project("name = \"demo\"\nentry = \"main\""), "build")
        assertNotEquals(0, missing.code, missing.out)
        assertTrue(missing.out.contains("path") && missing.out.contains("no default"), missing.out)

        File(dir, "proj").deleteRecursively()
        val wrong = mez(project("name = \"demo\"\npath = \"src/ap.mz\"\nentry = \"main\""), "dev", "--no-watch")
        assertNotEquals(0, wrong.code, wrong.out)
        assertTrue(wrong.out.contains("Mezze.toml:7") && wrong.out.contains("did you mean path = \"src/app.mz\"?"), wrong.out)
    }

    @Test
    fun `every problem is reported in one run`() {
        val root = project("name = \"Demo App\"\npath = \"src/app.mz\"\nentyr = \"main\"")
        val r = mez(root, "check", env = mapOf("MEZZE_JAVA_OPTS" to " "))
        assertNotEquals(0, r.code, r.out)
        assertTrue(r.out.contains("4 problems in the configuration"), r.out)
        assertTrue(r.out.contains("name = \"demo-app\""), r.out)
        assertTrue(r.out.contains("did you mean `entry`?"), r.out)
        assertTrue(r.out.contains("env MEZZE_JAVA_OPTS"), r.out)
    }

    @Test
    fun `an entry that the app file does not define gets a did-you-mean at build time`() {
        val root = project("name = \"demo\"\npath = \"src/app.mz\"\nentry = \"mian\"")
        val r = mez(root, "build")
        assertNotEquals(0, r.code, r.out)
        assertTrue(r.out.contains("'mian'") && r.out.contains("Mezze.toml:8") && r.out.contains("did you mean `main`?"), r.out)
    }

    @Test
    fun `mez config shows settings with sources and is in the help`() {
        val root = project(app + "\nnative = { build = \"full\" }")
        val r = mez(root, "config", "--jvm-opt=-Xmx1g")
        assertEquals(0, r.code, r.out)
        assertTrue(Regex("native\\.build\\s+full\\s+Mezze\\.toml:9").containsMatchIn(r.out), r.out)
        assertTrue(Regex("jvm\\s+-Xmx1g\\s+flag --jvm-opt").containsMatchIn(r.out), r.out)
        assertTrue(Regex("home\\s+${Regex.escape(home.path)}\\s+env MEZZE_HOME").containsMatchIn(r.out), r.out)
        assertTrue(mez(root, "--help").out.contains("config "), "mez help lists config")
    }
}
