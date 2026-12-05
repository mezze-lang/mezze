package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * The "'x' is exported from m" hint for an unbound name names the stdlib modules and the
 * modules this one imports that export it — never a module some earlier check in the same
 * process happened to load (it read a process-wide registry, so one test's modules showed
 * up in another's hint, and a replay from records differed from a cold check).
 */
class ExportedFromHintTest {
    @TempDir lateinit var dir: Path

    @BeforeEach fun setUp() { TypeChecker.clearCache(); ModuleResolver.clearCache() }
    @AfterEach fun tearDown() { TypeChecker.clearCache(); ModuleResolver.clearCache() }

    private fun errorsOf(project: Path, app: String): String {
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app.trimIndent(), "app.mz"), project, enablePrelude = true)
        return (r as? TypeChecker.TypeCheckResult.Failure)?.errors?.joinToString("\n") { it.message ?: "" } ?: "OK"
    }

    private fun project(name: String, vararg files: Pair<String, String>): Path {
        val p = Files.createDirectories(dir.resolve(name))
        for ((f, t) in files) p.resolve("$f.mz").writeText(t.trimIndent())
        return p
    }

    @Test
    fun `a module another check loaded is not named in this one's hint`() {
        val first = project("first", "zorbhelpers" to "pub let zorbify = { x: Int } -> x + 1")
        assertTrue(errorsOf(first, "use zorbhelpers::{zorbify}\nlet a = {} -> zorbify { x = 1 }") == "OK")
        val second = project("second", "other" to "pub let k = 1")
        val msg = errorsOf(second, "let b = {} -> zorbify { x = 2 }")
        assertTrue(msg.contains("zorbify"), msg)
        assertFalse(msg.contains("zorbhelpers"), msg)
    }

    @Test
    fun `an imported module that exports the name is named`() {
        val p = project("p", "util" to "pub let a = 1\npub let quuxify = { x: Int } -> x")
        val msg = errorsOf(p, "use util::{a}\nlet b = {} -> quuxify { x = a }")
        assertTrue(msg.contains("'quuxify' is exported from util"), msg)
    }

    @Test
    fun `a stdlib export is named though nothing loaded its module before`() {
        val p = project("s", "other" to "pub let k = 1")
        val msg = errorsOf(p, "let b = {} -> println { msg = \"hi\" }")
        assertTrue(msg.contains("exported from std::effects::log"), msg)
    }
}
