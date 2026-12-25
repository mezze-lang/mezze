package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * `mez exec` picks an app as every command does — the first `[[app]]`, or `--app <name>` — and a bare word is
 * only ever a script file. The old `mez exec <app>` is refused, pointing at `--app <app>`.
 */
class ExecAppSelectionTest {

    @TempDir
    lateinit var dir: Path

    private fun mez(vararg args: String): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = home().toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "mez did not finish")
        return process.exitValue() to output
    }

    /** [dir]'s toolchain home, holding the runtime jar a program runs on (`:cli:test` builds it first). */
    private fun home(): Path {
        val jar = java.io.File(System.getProperty("mezze.test.runtimeJar") ?: "")
        assertTrue(jar.isFile, "the runtime jar is built by :interpreter:runtimeShadowJar: $jar")
        val lib = dir.resolve(".home/lib").also { it.toFile().mkdirs() }
        val target = lib.resolve("mezze-runtime.jar")
        if (!target.toFile().exists()) java.nio.file.Files.copy(jar.toPath(), target)
        return dir.resolve(".home")
    }

    /** Two apps that each print their own name. */
    private fun twoApps() {
        dir.resolve("Mezze.toml").writeText(
            "[package]\nname = \"p\"\nversion = \"0.1.0\"\n" +
                "\n[[app]]\nname = \"first\"\npath = \"src/first.mz\"\nentry = \"main\"\n" +
                "\n[[app]]\nname = \"second\"\npath = \"src/second.mz\"\nentry = \"main\"\n",
        )
        dir.resolve("src").toFile().mkdirs()
        for (name in listOf("first", "second")) dir.resolve("src/$name.mz").writeText(
            "use std::effects::log::{ Console, println }\n\npub let main = {} -> perform Console in println { msg = \"ran $name\" }\n",
        )
    }

    @Test
    fun `no --app runs the first app, --app runs the named one`() {
        twoApps()
        val (code, out) = mez("exec")
        assertEquals(0, code, out)
        assertTrue("ran first" in out && "ran second" !in out, out)
        val (named, namedOut) = mez("exec", "--app", "second")
        assertEquals(0, named, namedOut)
        assertTrue("ran second" in namedOut && "ran first" !in namedOut, namedOut)
    }

    @Test
    fun `a bare app name is refused, pointing at --app, and nothing runs`() {
        twoApps()
        val (code, out) = mez("exec", "second")
        assertEquals(1, code, out)
        assertTrue("mez exec second" in out, out)
        assertTrue("`second` is an app: `mez exec` runs a script file, and picks an app with `--app`" in out, out)
        assertTrue("run `mez exec --app second`" in out, out)
        assertTrue("ran " !in out, "nothing runs: $out")
    }

    @Test
    fun `a bare word that is neither a file nor an app names both ways`() {
        twoApps()
        val (missing, missingOut) = mez("exec", "nope.mz")
        assertEquals(1, missing, missingOut)
        assertTrue("there is no file `nope.mz`" in missingOut, missingOut)
        val (word, wordOut) = mez("exec", "nope")
        assertEquals(1, word, wordOut)
        assertTrue("(apps: first, second)" in wordOut, wordOut)
    }

    @Test
    fun `a script file runs on its own`() {
        twoApps()
        val (code, out) = mez("exec", "src/second.mz")
        assertEquals(0, code, out)
        assertTrue("ran second" in out, out)
    }
}
