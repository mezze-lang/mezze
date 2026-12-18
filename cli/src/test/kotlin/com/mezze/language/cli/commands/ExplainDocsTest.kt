package com.mezze.language.cli.commands

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.nio.file.Paths

/**
 * `mez --explain CODE` for every code, and every doc's examples true: the program
 * under "## Example" reports the code it explains, and the one under "## How to
 * fix" checks clean — so a doc cannot show a fix that does not compile, or an
 * example the compiler no longer rejects that way.
 */
class ExplainDocsTest {

    @Test
    fun `every error code has a doc`() {
        val missing = ErrorCode.entries.filter { it != ErrorCode.UNCATEGORIZED && !ExplainDocs.hasDoc(it) }.map { it.display() }
        assertEquals(emptyList<String>(), missing, "codes without `mez --explain` docs")
    }

    @Test
    fun `docs are written in Mezze, with Mezze comments`() {
        for (code in ErrorCode.entries.map { it.display() }) {
            val doc = ExplainDocs.lookup(code) ?: continue
            assertTrue(doc.startsWith("# $code: "), "$code's doc starts with its code and title")
            for (block in blocks(doc)) assertTrue(block.lines().none { it.trimStart().startsWith("//") || it.contains(" // ") },
                "$code: a Mezze comment is `#`, not `//`:\n$block")
        }
    }

    @TestFactory
    fun `each doc's example reports its code, and its fix checks clean`(): List<DynamicTest> =
        ErrorCode.entries.map { it.display() }.distinct().mapNotNull { code ->
            val doc = ExplainDocs.lookup(code) ?: return@mapNotNull null
            val example = section(doc, "## Example")?.let { blocks(it).firstOrNull() }
            val fix = section(doc, "## How to fix")?.let { blocks(it).lastOrNull() }
            // A code no program can be made to report (an internal one, a limit) shows none; a project of several
            // files (`# file:`) is not one source.
            if (example == null || fix == null || "# file:" in example || code in NOT_ONE_FILE) return@mapNotNull null
            DynamicTest.dynamicTest(code) {
                val wrong = codesOf(example)
                assertTrue(code in wrong, "$code's example reports $wrong, not $code:\n$example")
                assertEquals(emptyList<String>(), codesOf(fix), "$code's fix does not check clean:\n$fix")
            }
        }

    /**
     * Docs whose example needs more than its one source: a module beside it (an import cycle, a module that failed,
     * a local module named like a stdlib one, a macro module). (V0802 is checked like any other: `mez check` finds it now.)
     */
    private val NOT_ONE_FILE = setOf("M0802", "M0804", "M0805", "V1001", "V1002", "V1003", "V1004")

    /** The text from [heading] up to the next `## `. */
    private fun section(doc: String, heading: String): String? {
        val at = doc.indexOf(heading).takeIf { it >= 0 } ?: return null
        val rest = doc.substring(at + heading.length)
        return rest.substringBefore("\n## ")
    }

    private fun blocks(text: String): List<String> =
        Regex("```mezze\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.groupValues[1] }.toList()

    /** The codes `mez check` reports of [source], as a one-file program: its parse errors', then its check's. */
    private fun codesOf(source: String): List<String> {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        val parsed = MezzeParser().parseWithRecovery(source, file = "doc.mz")
        val codes = parsed.errors.map { it.code.display() }.toMutableList()
        try {
            val r = TypeChecker(strictTopLevel = true).checkParsedModule(parsed.module, Paths.get("."), enablePrelude = true)
            if (r is TypeChecker.TypeCheckResult.Failure) codes += r.errors.map { it.code.display() }
        } catch (e: TypeCheckError) {
            codes += e.all().map { it.code.display() }
        } catch (e: com.mezze.language.typechecker.module.ModuleError) {
            codes += e.code.display()
        } catch (e: com.mezze.language.typechecker.ModuleError) {
            codes += com.mezze.language.typechecker.module.ModuleLoader.toModuleError(e).code.display()
        }
        return codes
    }
}
