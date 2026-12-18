package com.mezze.language.cli.commands

import com.mezze.language.langservice.printing.ErrorFormatter
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.typechecker.SourceContext
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleWarnings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * What `mez check` prints of a module's kept warnings, written as bytes straight from the kept row, is what
 * the formatter writes of each warning, a blank line after each — whatever the source's lines hold.
 */
class ModuleWarningsOutputTest {
    @TempDir lateinit var dir: File

    private val code = WarningCode.entries.first()

    private fun expected(file: String?, warnings: List<TypeChecker.TypeCheckWarning>): String {
        val lines = file?.let { f -> runCatching { SourceContext.Lines.of(File(f).readBytes()) }.getOrNull() }
        return buildString { for (w in warnings) append(ErrorFormatter.formatWarningIn(w, lines)).append("\n\n") }
    }

    private fun rendered(vararg modules: ModuleWarnings): String =
        ModuleWarningsOutput.render(modules.map(ModuleWarningsOutput::kept)).joinToString("") { String(it, Charsets.UTF_8) }

    @Test
    fun `kept warnings print as the formatter prints them`() {
        val src = File(dir, "m.mz").apply {
            writeText("let a = 1\n\tlet b =\t\"tab\"\r\nlet é = \"ünï\"\tx\rlet c = 3\n\n" + (1..12).joinToString("\n") { "line $it" })
        }
        val f = src.path
        val ws = listOf(
            TypeChecker.TypeCheckWarning("first", Loc(f, 1, 5, 1, 5), code),
            TypeChecker.TypeCheckWarning("a tab before", Loc(f, 2, 6, 2, 6), code),
            // `b =<tab>"`: the underline runs out to the tab's stop, as the formatter draws it.
            TypeChecker.TypeCheckWarning("a tab inside", Loc(f, 2, 6, 2, 10), code),
            TypeChecker.TypeCheckWarning("not ascii — ünï", Loc(f, 3, 10, 3, 14), null),
            TypeChecker.TypeCheckWarning("across lines", Loc(f, 4, 2, 6, 1), code),
            TypeChecker.TypeCheckWarning("last line", Loc(f, 17, 1, 17, 7), code),
            TypeChecker.TypeCheckWarning("past the end", Loc(f, 99, 1, 99, 2), code),
            TypeChecker.TypeCheckWarning("elsewhere", Loc("/nowhere/else.mz", 2, 1, 2, 3), code),
            TypeChecker.TypeCheckWarning("no file", Loc("", 1, 1, 1, 1), code),
            TypeChecker.TypeCheckWarning("nowhere at all  ", null, code),
            TypeChecker.TypeCheckWarning("ends wide", Loc(f, 1, 9, 1, 3), null),
        )
        assertEquals(expected(f, ws), rendered(ModuleWarnings("app::m", f, "k", ws)))
    }

    @Test
    fun `a warning's fix as code is drawn as the formatter draws it`() {
        val f = File(dir, "w.mz").apply { writeText("type C = | Red, Green |\nlet c = Gren\n") }.path
        val at = Loc(f, 2, 9, 2, 12)
        val ws = listOf(TypeChecker.TypeCheckWarning(
            "`Gren` is not a declared constructor", at, WarningCode.W0701_LIKELY_MISSPELLED_TAG,
            hints = listOf("a hint"),
            fixHints = listOf(com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(at, "Green", "did you mean `Green`?")),
        ))
        val out = rendered(ModuleWarnings("app::w", f, "k", ws))
        assertEquals(expected(f, ws), out)
        org.junit.jupiter.api.Assertions.assertTrue("help: did you mean `Green`?" in out && "let c = Green" in out, out)
    }

    @Test
    fun `a module without a readable source prints its warnings without lines, and modules print by path`() {
        val b = listOf(TypeChecker.TypeCheckWarning("gone", Loc(File(dir, "gone.mz").path, 3, 1, 3, 2), code))
        val a = File(dir, "a.mz").apply { writeText("x\ny\n") }.path.let { f ->
            ModuleWarnings("app::a", f, "k", listOf(TypeChecker.TypeCheckWarning("there", Loc(f, 2, 1, 2, 1), code)))
        }
        val gone = ModuleWarnings("app::b", File(dir, "gone.mz").path, "k", b)
        val none = ModuleWarnings("app::c", null, "k", listOf(TypeChecker.TypeCheckWarning("no source", Loc("x.mz", 1, 1, 1, 1), code)))
        assertEquals(expected(a.file, a.warnings) + expected(gone.file, b) + expected(null, none.warnings), rendered(none, gone, a))
    }
}
