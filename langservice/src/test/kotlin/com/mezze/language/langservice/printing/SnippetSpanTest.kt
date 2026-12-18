package com.mezze.language.langservice.printing

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.ParseException
import com.mezze.language.typechecker.TypeCheckError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Where the text output's underline goes. A [Loc]'s columns count UTF-16 code
 * units; the underline goes under what a terminal shows — a tab out to its stop,
 * a wide character two cells — and a span over several lines is underlined on its
 * first line (to the line's end) and its last (from the code's start), where it
 * used to get one caret on its first line and nothing to say where it ended.
 */
class SnippetSpanTest {

    private val f = "let f = { a: Int } -> a"

    private fun shown(source: String, loc: Loc): String =
        ErrorFormatter.format(TypeCheckError("m", loc, code = ErrorCode.T0201_TYPE_MISMATCH), source)

    private fun lines(vararg l: String) = l.joinToString("\n")

    @Test
    fun `a one-character span gets one caret`() {
        val src = lines(f, "let x = f { a = y }")
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:2:17",
                "   |",
                " 1 | let f = { a: Int } -> a",
                " 2 | let x = f { a = y }",
                "   |                 ^",
                "   |",
            ),
            shown(src, Loc("t.mz", 2, 17, 2, 17)),
        )
    }

    @Test
    fun `a span after a tab is underlined where the terminal shows it`() {
        val src = lines(f, "\tlet x = f { a = \"s\" }")
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:2:18",
                "   |",
                " 1 | let f = { a: Int } -> a",
                " 2 |     let x = f { a = \"s\" }",
                "   |                     ^^^",
                "   |",
            ),
            shown(src, Loc("t.mz", 2, 18, 2, 20)),
        )
    }

    @Test
    fun `a span after non-ASCII text is underlined under it`() {
        // é is one code unit and one cell; the emoji two units and two cells; 漢 one unit and two cells.
        val line = "let u = { s = \"é😀漢\", n = f { a = \"s\" } }"
        val col = line.indexOf("\"s\"") + 1
        assertEquals(35, col)
        val shownText = shown(lines(f, line), Loc("t.mz", 2, col, 2, col + 2))
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:2:35",
                "   |",
                " 1 | let f = { a: Int } -> a",
                " 2 | $line",
                // 35 columns in, plus one cell for the wide 漢: the caret starts at cell 36.
                "   | " + " ".repeat(35) + "^^^",
                "   |",
            ),
            shownText,
        )
    }

    @Test
    fun `a span over lines is underlined on its first line and its last`() {
        val src = lines("let x: Int = match 1 is", "  1 -> \"a\"", "  _ -> \"b\"", "")
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:1:14",
                "   |",
                " 1 | let x: Int = match 1 is",
                "   |              ^^^^^^^^^^",
                " 2 |   1 -> \"a\"",
                " 3 |   _ -> \"b\"",
                "   |   ^^^^^^^^",
                " 4 | ",
                "   |",
            ),
            // Ends at the newline that closes line 3, as the parser spans it.
            shown(src, Loc("t.mz", 1, 14, 3, 11)),
        )
    }

    @Test
    fun `a long span shows its first two lines and its last two`() {
        val src = (1..9).joinToString("\n") { "  line $it" }
        assertEquals(
            lines(
                "error[T0201]: m",
                "  --> t.mz:1:3",
                "   |",
                " 1 |   line 1",
                "   |   ^^^^^^",
                " 2 |   line 2",
                "   ...",
                " 7 |   line 7",
                " 8 |   line 8",
                "   |   ^^^^",
                " 9 |   line 9",
                "   |",
            ),
            shown(src, Loc("t.mz", 1, 3, 8, 6)),
        )
    }

    @Test
    fun `a parse error after a tab is pointed at where the terminal shows it`() {
        val src = "let a = 1\n\tlet b = not 5"
        val e = ParseException("Mezze has no `not` operator", 0, line = 2, column = 10, sourceCode = src, file = "t.mz", length = 3,
            code = ErrorCode.P0139_NOT_MEZZE_SYNTAX)
        assertEquals(
            lines(
                "error[P0139]: Mezze has no `not` operator",
                "  --> t.mz:2:10",
                // The same frame as a type error's: gutter, context, the caret row under the `|`.
                "   |",
                " 1 | let a = 1",
                " 2 |     let b = not 5",
                "   |             ^^^",
                "   |",
            ),
            ParseErrorFormatter.format(e),
        )
    }
}
