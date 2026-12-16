package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * `mez check` of a project one of whose modules fails in a declaration that is not a `let` — a type, an
 * impl: the error is reported once, in that module's file; what checked there imports; a name that failed
 * (or uses one that did) is one error at the import, and a call of a failed impl's operation one error
 * where it is, naming the impl's fault. Never "undefined", "unknown type" or "does not implement" at the
 * importer's uses. An import cycle is said once. The check fails; fixed, it passes; broken again, it fails.
 */
class CheckDeclarationErrorImportTest {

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

    private val brokenLib = "pub let one = 1\n\npub type Box = { v: Int }\n\npub type Bad = { w: Nope }\n\npub let unbad = {b: Bad} -> b.w\n\n" +
        "ability Measure for 'a where {\n  measure: {it: 'a} -> Int\n}\n\nimpl Measure for Box where {\n  measure = {it} -> it.v + \"a\"\n}\n"
    private val fixedLib = brokenLib.replace("Nope", "Int").replace("it.v + \"a\"", "it.v + 1")

    private fun project(app: String) {
        dir.resolve("Mezze.toml").writeText("[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"main\"\n\n[dependencies]\n")
        dir.resolve("src").toFile().mkdirs()
        dir.resolve("src/lib.mz").writeText(brokenLib)
        dir.resolve("src/app.mz").writeText(app)
    }

    private val app = "use lib::{ one, Box, Bad, unbad, Measure }\n\nlet total = {} -> one + 1\nlet s = {b: Box} -> b.measure {}\n\nlet main = {} -> {}\n"

    @Test
    fun `an importer of a module whose type and impl fail gets the rest, and one error per thing it needs that failed`() {
        project(app)
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        assertTrue("error[T0213]" in out && "src/lib.mz:5:21" in out, out)
        assertTrue("error[V0402]" in out && "src/lib.mz:14:28" in out, out)
        assertTrue("error[M0804]: 'Bad' in module 'lib' has a type error (src/lib.mz:5:21) — fix it there" in out && "src/app.mz:1:22" in out, out)
        assertTrue("error[M0804]: 'unbad' in module 'lib' uses 'Bad', which has a type error (src/lib.mz:5:21) — fix it there" in out && "src/app.mz:1:27" in out, out)
        assertTrue("error[M0804]: 'impl Measure for Box' in module 'lib' has a type error (src/lib.mz:14:28) — fix it there" in out && "src/app.mz:4:21" in out, out)
        assertTrue("warning[W0601]: Module 'lib' has 2 type errors (src/lib.mz:5:21, and more): its declarations that failed to check are missing until it is fixed" in out, out)
        assertFalse("V0702" in out || "Undefined" in out || "does not implement" in out || "Module 'lib' has errors" in out, out)
        assertEquals(5, Regex("error\\[").findAll(out).count(), out)
    }

    @Test
    fun `an import cycle is said once, with its modules, and nothing it names is undefined`() {
        dir.resolve("Mezze.toml").writeText("[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"main\"\n\n[dependencies]\n")
        dir.resolve("src").toFile().mkdirs()
        dir.resolve("src/lib.mz").writeText("use app::{ x }\n\npub let one = 1\n")
        dir.resolve("src/app.mz").writeText("use lib::{ one }\n\npub let x = 2\nlet total = {} -> one + 1\n\nlet main = {} -> {}\n")
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        assertEquals(1, Regex("error\\[").findAll(out).count(), out)
        assertTrue("error[M0802]: Circular dependency detected: app -> lib -> app" in out || "error[M0802]: Circular dependency detected: lib -> app -> lib" in out, out)
        assertFalse("V0702" in out || "Undefined" in out || "has errors" in out, out)
    }

    @Test
    fun `fixing the module passes, and breaking it again fails again - no run replays another`() {
        project(app)
        fun settle() = Thread.sleep(2_100)
        assertEquals(4, mez("check").first)
        settle()
        assertEquals(4, mez("check").first, "broken, again")
        dir.resolve("src/lib.mz").writeText(fixedLib); settle()
        val (fixedCode, fixedOut) = mez("check")
        assertEquals(0, fixedCode, fixedOut)
        settle()
        assertEquals(0, mez("check").first, "fixed, again")
        dir.resolve("src/lib.mz").writeText(brokenLib); settle()
        val (code, out) = mez("check")
        assertEquals(4, code, out)
        assertTrue("'impl Measure for Box' in module 'lib' has a type error (src/lib.mz:14:28)" in out, out)
        settle()
        assertEquals(4, mez("check").first, "broken, again")
    }

    @Test
    fun `build refuses while an imported module has a failed impl`() {
        project("use lib::{ one }\n\nlet main = {} -> one\n")
        val (code, out) = mez("build")
        assertTrue(code != 0, out)
        assertTrue("src/lib.mz:14:28" in out, out)
    }
}
