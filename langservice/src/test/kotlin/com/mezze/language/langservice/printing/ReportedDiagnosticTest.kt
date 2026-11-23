package com.mezze.language.langservice.printing

import com.mezze.language.langservice.diagnostics.JsonDiagnosticFormatter
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ErrorOrigin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A diagnostic an import reported is shown against the file it is in, not the
 * file being checked; an import cycle shows each `use` that forms it.
 */
class ReportedDiagnosticTest {

    @TempDir
    lateinit var dir: Path

    private fun file(name: String, text: String): String = dir.resolve(name).also { it.writeText(text) }.toString()

    @Test
    fun `an imported module's diagnostic is shown against its own file`() {
        val l = file("l.mz", "pub let f = { x: Int } -> x - \"s\"\n")
        val error = TypeChecker.TypeCheckError(
            phase = "Type Checking", message = "Cannot use '-' with Str, Int", loc = Loc(l, 1, 27, 1, 33),
            code = ErrorCode.V0402_ABILITY_NOT_SATISFIED, origin = ErrorOrigin("l", 0),
        )
        val shown = ErrorFormatter.formatReported(error, "use l\nlet main = {} -> {}\n")
        assertTrue("--> $l:1:27" in shown, shown)
        assertTrue("pub let f = { x: Int } -> x - \"s\"" in shown, "the line it is about, from its file:\n$shown")
        assertTrue("let main" !in shown, "not the checked module's text:\n$shown")
    }

    @Test
    fun `the checked module's own diagnostic is shown against the source given`() {
        val error = TypeChecker.TypeCheckError(
            phase = "Validation", message = "Module 'l' has errors", loc = Loc("app.mz", 1, 1, 1, 5),
            code = ErrorCode.M0804_MODULE_HAS_ERRORS, hints = listOf("fix the errors reported in l first"),
        )
        val shown = ErrorFormatter.formatReported(error, "use l\nlet main = {} -> {}\n")
        assertEquals("error[M0804]: Module 'l' has errors", shown.lines().first())
        assertTrue("--> app.mz:1:1" in shown && " 1 | use l" in shown, shown)
        assertTrue(shown.trimEnd().endsWith("= hint: fix the errors reported in l first"), shown)
    }

    @Test
    fun `an import cycle shows every use that forms it, then its hint`() {
        val a = file("a.mz", "use b\n")
        val b = file("b.mz", "use a\n")
        val error = TypeChecker.TypeCheckError(
            phase = "ImportResolution", message = "Circular dependency detected: a -> b -> a",
            loc = Loc(a, 1, 1, 1, 5), related = listOf(Loc(b, 1, 1, 1, 5)),
            code = ErrorCode.M0802_CIRCULAR_DEPENDENCY, hints = listOf("break the cycle"),
            origin = ErrorOrigin.cycle("Circular dependency detected: a -> b -> a"),
        )
        val shown = ErrorFormatter.formatReported(error, "use a\n")
        val at = shown.lines().filter { "-->" in it }.map { it.trim() }
        assertEquals(listOf("--> $a:1:1", "--> $b:1:1"), at)
        assertTrue(" 1 | use b" in shown && " 1 | use a" in shown, shown)
        assertTrue(shown.indexOf("--> $b") < shown.indexOf("= hint: break the cycle"), shown)

        val json = JsonDiagnosticFormatter.fromTypeCheckError(error)
        assertEquals(a, json.location?.file)
        assertEquals(listOf(b), json.related?.map { it.file })
        assertNull(JsonDiagnosticFormatter.fromTypeCheckError(error.copy(related = emptyList())).related)
    }
}
