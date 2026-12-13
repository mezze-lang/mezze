package com.mezze.language.cli.commands

import com.mezze.interpreter.polyglot.PolyglotManifest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The provider contract, end to end, for a language mez has never heard of.
 *
 * A provider package for the made-up language `made_up` — a manifest and one
 * jar, nothing else — declares a launcher (a main class in its jar, told its
 * own path by `--me={self}`), an install that runs that launcher, and context
 * options with `{runtime_dir}`. A project that declares `[polyglot.made_up]`
 * and syncs gets: the launcher written beside the merged dependency jar,
 * `{launcher.mk}` expanded to it, the install run THROUGH it (so the program
 * really ran on the jar set and was told a path that exists), and the options
 * reaching the context config the runtime builds — with zero code in mez for
 * the language.
 */
class FakeProviderContractTest {

    @TempDir lateinit var tmp: Path

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    /** A jar holding `madeup.Main`: records the path it was told is itself, and the packages, into the install dir. */
    private fun providerJar(dir: File): File {
        val src = File(dir, "src/madeup/Main.java").apply { parentFile.mkdirs() }
        src.writeText(
            """
            package madeup;
            public class Main {
                public static void main(String[] a) throws Exception {
                    String self = null, dest = null;
                    java.util.List<String> pk = new java.util.ArrayList<>();
                    for (int i = 0; i < a.length; i++) {
                        if (a[i].startsWith("--me=")) self = a[i].substring(5);
                        else if (a[i].equals("--into")) dest = a[++i];
                        else pk.add(a[i]);
                    }
                    java.nio.file.Files.createDirectories(java.nio.file.Path.of(dest));
                    java.nio.file.Files.writeString(java.nio.file.Path.of(dest, "installed.txt"),
                        "self=" + self + "\npackages=" + String.join(",", pk) + "\n");
                }
            }
            """.trimIndent(),
        )
        val classes = File(dir, "classes").apply { mkdirs() }
        val javac = assertNotNull(ToolProvider.getSystemJavaCompiler(), "a JDK compiler")
        assertEquals(0, javac.run(null, null, null, "-d", classes.absolutePath, src.absolutePath))
        val jar = File(dir, "made-up-lang.jar")
        JarOutputStream(jar.outputStream()).use { j ->
            j.putNextEntry(JarEntry("madeup/Main.class")); j.write(File(classes, "madeup/Main.class").readBytes()); j.closeEntry()
        }
        return jar
    }

    @Test
    fun `a provider for a made-up language works through sync with nothing in mez for it`() {
        val root = tmp.toFile()
        val runtime = File(System.getProperty("mezze.test.runtimeJar") ?: error("mezze.test.runtimeJar not set"))
        val home = File(root, ".home").apply { File(this, "lib").mkdirs() }
        Files.copy(runtime.toPath(), File(home, "lib/mezze-runtime.jar").toPath())
        val deps = File(root, ".deps-cache")

        val jar = providerJar(File(root, "build-provider"))
        val provider = File(root, "made-up-provider").apply { mkdirs() }
        File(provider, "Mezze.toml").writeText(
            """
            [package]
            name = "made_up_provider"
            version = "1.0.0"

            [polyglot.provider]
            language    = "made_up"
            install     = "{launcher.mk} --into {dest} {packages}"
            runtime_env = "MADE_UP_PATH"
            runtime_dir = ".deps/made_up"

            [polyglot.provider.launchers.mk]
            main = "madeup.Main"
            self = "--me={self}"

            [polyglot.provider.options]
            "made_up.Fixed" = "1"

            [polyglot.provider.options_if_installed]
            "made_up.Root" = "{runtime_dir}"

            [jars]
            made_up_lang = "${jar.toURI()}#sha256:${sha(jar)}"
            """.trimIndent() + "\n",
        )
        val app = File(root, "app").apply { File(this, "src").mkdirs() }
        File(app, "src/app.mz").writeText("let main = {} -> {}\n")
        File(app, "Mezze.toml").writeText(
            """
            [package]
            name = "app"
            version = "0.1.0"

            [[app]]
            name = "app"
            path = "src/app.mz"
            entry = "main"

            [polyglot.made_up]
            packages = ["thing==1", "other"]

            [polyglot.made_up.options]
            User = "u"

            [path-dependencies]
            made_up_provider = "${provider.absolutePath}"
            """.trimIndent() + "\n",
        )

        val p = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath,
            "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "sync")
            .directory(app).redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = home.absolutePath; it.environment()["MEZZE_DEPS_DIR"] = deps.absolutePath }
            .start()
        p.outputStream.close()
        val out = com.mezze.testing.ChildOutput.within(p, 5, TimeUnit.MINUTES, "mez sync did not finish")
        assertEquals(0, p.exitValue(), out)

        // The install ran through the launcher, which was told a path that is itself.
        val installed = File(app, ".deps/made_up/installed.txt")
        assertTrue(installed.isFile, "the install template ran:\n$out")
        val lines = installed.readLines().associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("thing==1,other", lines["packages"])
        val self = File(lines.getValue("self"))
        assertTrue(self.isFile && self.canExecute(), "the launcher's own path exists and runs: $self")
        assertEquals("mk", self.name)
        assertEquals(File(deps, "store/jarsets").canonicalPath, self.parentFile.parentFile.parentFile.canonicalPath,
            "it lives beside the merged dependency jar")
        assertTrue(File(self.parentFile.parentFile, "deps.jar").isFile)
        assertTrue(self.readText().contains("madeup.Main") && out.contains("'${self.absolutePath}' --into"),
            "{launcher.mk} expanded to it:\n$out")

        // The options reach the context the runtime builds for the language.
        val setup = PolyglotManifest.guestSetup(PolyglotManifest.load(app), app, setOf("made_up"))
        assertEquals(
            mapOf(
                "made_up.Fixed" to "1",
                "made_up.Root" to File(app, ".deps/made_up").canonicalPath,
                "made_up.User" to "u",
            ),
            setup.options["made_up"],
        )
    }
}
