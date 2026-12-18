package com.mezze.language.langservice.printing

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.DiagnosticNote
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.Label
import com.mezze.language.parsedast.diagnostics.MezzeDiagnostic
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The code frame of a diagnostic with labelled spans, Rust's way: one frame per
 * file, its lines in order, a gap elided, `^^^` under the primary span and `---`
 * under a secondary one, each with what it says, every row under the `|` gutter;
 * and a fix as code (`help:` and the line as it would read).
 */
class LabelledFrameTest {

    private fun lines(vararg l: String) = l.joinToString("\n")

    private fun error(loc: Loc, vararg labels: Label, fixes: List<FixHint> = emptyList()) =
        TypeCheckError("m", loc, code = ErrorCode.T0201_TYPE_MISMATCH, labels = labels.toList(), fixHints = fixes)

    @Test
    fun `two labels on one line share its underline row, the left one's message hanging below`() {
        val src = lines("let f = { a: Int } -> a", "let x = f { a = \"s\" }")
        val at = Loc("t.mz", 2, 17, 2, 19)
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:2:17",
                "   |",
                " 1 | let f = { a: Int } -> a",
                " 2 | let x = f { a = \"s\" }",
                "   |         -       ^^^ this is Str",
                "   |         |",
                "   |         `f` takes `a` as Int",
                "   |",
            ),
            ErrorFormatter.format(error(at, Label.primary(at, "this is Str"), Label.secondary(Loc("t.mz", 2, 9, 2, 9), "`f` takes `a` as Int")), src),
        )
    }

    @Test
    fun `three labels on one line hang right to left`() {
        val src = "let x = a + b + c"
        val c = Loc("t.mz", 1, 17, 1, 17)
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:1:17",
                "   |",
                " 1 | let x = a + b + c",
                "   |         -   -   ^ three",
                "   |         |   |",
                "   |         |   two",
                "   |         one",
                "   |",
            ),
            ErrorFormatter.format(
                error(c, Label.secondary(Loc("t.mz", 1, 9, 1, 9), "one"), Label.secondary(Loc("t.mz", 1, 13, 1, 13), "two"), Label.primary(c, "three")),
                src,
            ),
        )
    }

    @Test
    fun `labels far apart are shown in line order with the gap elided`() {
        val src = lines("let x = 1", "", "let a = 2", "let b = 3", "let c = 4", "let d = 5", "let e = 6", "let f = 7", "let x = 2", "let g = 8")
        val again = Loc("t.mz", 9, 5, 9, 5)
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:9:5",
                "    |",
                "  1 | let x = 1",
                "    |     - first declared here",
                "    ...",
                "  7 | let e = 6",
                "  8 | let f = 7",
                "  9 | let x = 2",
                "    |     ^ declared again here",
                " 10 | let g = 8",
                "    |",
            ),
            ErrorFormatter.format(error(again, Label.primary(again, "declared again here"), Label.secondary(Loc("t.mz", 1, 5, 1, 5), "first declared here")), src),
        )
    }

    @Test
    fun `one line between two labelled ones is shown, not elided`() {
        val src = lines("let a = 1", "let b = 2", "let c = 3", "let d = 4", "let e = 5")
        val at = Loc("t.mz", 5, 5, 5, 5)
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:5:5",
                "   |",
                " 1 | let a = 1",
                "   |     - here",
                " 2 | let b = 2",
                " 3 | let c = 3",
                " 4 | let d = 4",
                " 5 | let e = 5",
                "   |     ^",
                "   |",
            ),
            ErrorFormatter.format(error(at, Label.secondary(Loc("t.mz", 1, 5, 1, 5), "here")), src),
        )
    }

    @Test
    fun `a label in another file gets a frame of its own, from that file`() {
        val app = "let y = lib::f { a = \"s\" }"
        val lib = lines("## doubles", "pub let f = { a: Int } -> a")
        val at = Loc("app.mz", 1, 22, 1, 24)
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> app.mz:1:22",
                "   |",
                " 1 | let y = lib::f { a = \"s\" }",
                "   |                      ^^^ this is Str",
                "   |",
                "  --> lib.mz:2:9",
                "   |",
                " 2 | pub let f = { a: Int } -> a",
                "   |         - `f` takes `a` as Int",
                "   |",
            ),
            ErrorFormatter.format(
                error(at, Label.primary(at, "this is Str"), Label.secondary(Loc("lib.mz", 2, 9, 2, 9), "`f` takes `a` as Int")),
                app, sourceOf = { if (it == "lib.mz") lib else null },
            ),
        )
    }

    @Test
    fun `labels after a wide character and a tab are drawn where the terminal shows them`() {
        // 漢 is one code unit and two cells; the tab runs to column 5.
        val src = "\tlet u = { s = \"漢\", n = f { a = \"s\" } }"
        val wide = src.indexOf("\"漢\"") + 1
        val s = src.indexOf("\"s\"") + 1
        val at = Loc("t.mz", 1, s, 1, s + 2)
        // Visual: the tab takes 4 cells where it is 1 unit (+3); 漢 two cells (+1 after it).
        val wideAt = wide + 3
        val sAt = s + 3 + 1
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:1:$s",
                "   |",
                " 1 |     let u = { s = \"漢\", n = f { a = \"s\" } }",
                "   | " + " ".repeat(wideAt - 1) + "----" + " ".repeat(sAt - wideAt - 4) + "^^^ this is Str",
                "   | " + " ".repeat(wideAt - 1) + "|",
                "   | " + " ".repeat(wideAt - 1) + "this is text",
                "   |",
            ),
            ErrorFormatter.format(error(at, Label.primary(at, "this is Str"), Label.secondary(Loc("t.mz", 1, wide, 1, wide + 2), "this is text")), src),
        )
    }

    @Test
    fun `a fix is shown as the line would read, the new code marked`() {
        val src = lines("let greet = { name } -> name", "pub let main = {} -> greet { nmae = \"x\" }")
        val at = Loc("t.mz", 2, 30, 2, 33)
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:2:30",
                "   |",
                " 1 | let greet = { name } -> name",
                " 2 | pub let main = {} -> greet { nmae = \"x\" }",
                "   |                              ^^^^",
                "   |",
                "  = hint: `greet` takes `name`",
                "help: pass it as `name`",
                "   |",
                " 2 | pub let main = {} -> greet { name = \"x\" }",
                "   |                              ~~~~",
            ),
            ErrorFormatter.format(
                TypeCheckError("m", at, code = ErrorCode.T0201_TYPE_MISMATCH, hints = listOf("`greet` takes `name`"),
                    fixHints = listOf(FixHint.Suggestion(at, "name", "pass it as `name`"))),
                src,
            ),
        )
    }

    @Test
    fun `an insertion is marked with +, a deletion with - under what goes`() {
        val src = "let x = f { a = 1 }"
        val one = Loc("t.mz", 1, 17, 1, 17)
        val insert = ErrorFormatter.format(
            error(one, fixes = listOf(FixHint.Suggestion(one, "Some { val = ", "wrap it", FixHint.Placement.BEFORE))), src,
        )
        assertEquals(
            lines(
                "help: wrap it",
                "   |",
                " 1 | let x = f { a = Some { val = 1 }",
                "   |                 +++++++++++++",
            ),
            insert.substringAfter("   |\nhelp").let { "help$it" },
        )
        val delete = ErrorFormatter.format(error(one, fixes = listOf(FixHint.Suggestion(Loc("t.mz", 1, 11, 1, 19), "", "remove the argument"))), src)
        assertEquals(
            lines(
                "help: remove the argument",
                "   |",
                " 1 | let x = f { a = 1 }",
                "   |           ---------",
            ),
            delete.substringAfter("   |\nhelp").let { "help$it" },
        )
    }

    @Test
    fun `a fix whose file cannot be read is said in the help line`() {
        val at = Loc("t.mz", 1, 1, 1, 4)
        assertEquals(
            lines("error[T0201]: m", "  --> t.mz:1:1", "help: pass it as `name`: `name`"),
            ErrorFormatter.format(error(at, fixes = listOf(FixHint.Suggestion(at, "name", "pass it as `name`")))),
        )
    }

    @Test
    fun `a check result's labels and related places are drawn in its frame`() {
        val src = lines("use a", "use b", "let x = 1")
        val e = TypeChecker.TypeCheckError(
            phase = "Validation", message = "m", loc = Loc("t.mz", 1, 5, 1, 5), code = ErrorCode.T0201_TYPE_MISMATCH,
            related = listOf(Loc("t.mz", 2, 5, 2, 5)), labels = listOf(Label.secondary(Loc("t.mz", 3, 5, 3, 5), "and here")),
        )
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:1:5",
                "   |",
                " 1 | use a",
                "   |     ^",
                " 2 | use b",
                "   |     -",
                " 3 | let x = 1",
                "   |     - and here",
                "   |",
            ),
            ErrorFormatter.format(e, src),
        )
    }

    @Test
    fun `a parse error draws its frame as a type error does, its labels and fixes too`() {
        val src = "let a = (1 +\n"
        val e = com.mezze.language.parser.ParseException(
            "Unclosed `(`", 0, line = 2, column = 1, sourceCode = src, file = "t.mz", code = ErrorCode.P0101_EXPECTED_TOKEN,
            labels = listOf(Label.secondary(Loc("t.mz", 1, 9, 1, 9), "this `(` is never closed")),
            fixHints = listOf(FixHint.Suggestion(Loc("t.mz", 1, 12, 1, 12), ")", "close it", FixHint.Placement.AFTER)),
        )
        assertEquals(
            lines(
                "error[P0101]: Unclosed `(`",
                "  --> t.mz:2:1",
                "   |",
                " 1 | let a = (1 +",
                "   |         -   ^ unexpected end of file",
                "   |         |",
                "   |         this `(` is never closed",
                " 2 | ",
                "   |",
                "help: close it",
                "   |",
                " 1 | let a = (1 +)",
                "   |             +",
            ),
            ParseErrorFormatter.format(e),
        )
    }

    @Test
    fun `a diagnostic's notes are secondary labels in its frame`() {
        val src = lines("type A = {}", "type A = {}")
        val d = MezzeDiagnostic(
            ErrorCode.V0701_DUPLICATE_DECLARATION, "duplicate", Loc("t.mz", 2, 6, 2, 6),
            notes = listOf(DiagnosticNote("first declared here", Loc("t.mz", 1, 6, 1, 6))),
        )
        assertEquals(
            lines(
                "error[V0701]: duplicate",
                "  --> t.mz:2:6",
                "   |",
                " 1 | type A = {}",
                "   |      - first declared here",
                " 2 | type A = {}",
                "   |      ^",
                "   |",
            ),
            ErrorFormatter.formatDiagnostic(d, src),
        )
    }
}
