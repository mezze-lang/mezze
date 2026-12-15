package com.mezze.language.parser

import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.diagnostics.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail

/**
 * P0139: another language's spelling — `not x`, `return x`, a tuple, a positional
 * field — is named for what it is, with Mezze's own form as the hint, and the
 * error points at the foreign word. Before, these read "Function calls must use
 * {} syntax" (`not`/`return`), "Expected ')' but got ','" (a tuple) and
 * "Expected 'effect' but got '.'" (`t.0`), none of which says what to write.
 */
class NotMezzeSyntaxTest {

    private val parser = MezzeParser()

    private fun errorFor(src: String): ParseException =
        try {
            parser.parseParsedModule(src, "t.mz")
            fail("expected a parse error for <<$src>>")
        } catch (e: ParseException) {
            e
        }

    /** The error's code, message, place (line, column, length) and hints. */
    private fun assertError(src: String, message: String, line: Int, column: Int, length: Int, hint: String) {
        val e = errorFor(src)
        assertEquals(ErrorCode.P0139_NOT_MEZZE_SYNTAX, e.code, e.errorMessage)
        assertEquals(message, e.errorMessage)
        assertEquals(listOf(line, column, length), listOf(e.line, e.column, e.length), "line, column, length")
        assertEquals(listOf(hint), e.hints)
    }

    @Test
    fun `not before a value is Bool negation, which is a method`() {
        assertError(
            "let a = not 5",
            "Mezze has no `not` operator: negate a Bool with its `.not {}` method",
            1, 9, 3,
            "write `5.not {}`; for an expression, parenthesise it first: `(a == b).not {}`",
        )
        assertError(
            "let a = True\nlet b = not a",
            "Mezze has no `not` operator: negate a Bool with its `.not {}` method",
            2, 9, 3,
            "write `a.not {}`; for an expression, parenthesise it first: `(a == b).not {}`",
        )
    }

    @Test
    fun `not called with parentheses is the same mistake`() {
        assertError(
            "let a = True\nlet b = not(a)",
            "Mezze has no `not` operator: negate a Bool with its `.not {}` method",
            2, 9, 3,
            "write `a.not {}`; for an expression, parenthesise it first: `(a == b).not {}`",
        )
    }

    @Test
    fun `return is the value of the body`() {
        assertError(
            "let f = { a: Int } -> return a",
            "Mezze has no `return` keyword: a function's result is the value of its body",
            1, 23, 6,
            "write `a` on its own — in a `do` block, the last expression is the block's result. To leave early, " +
                "`std::effects::early_return` has a `return` function: `return { val = a }`, run under `perform EarlyReturn in …`",
        )
        assertError(
            "let f = { a: Int } -> do\n  let b = a + 1\n  return b",
            "Mezze has no `return` keyword: a function's result is the value of its body",
            3, 3, 6,
            "write `b` on its own — in a `do` block, the last expression is the block's result. To leave early, " +
                "`std::effects::early_return` has a `return` function: `return { val = b }`, run under `perform EarlyReturn in …`",
        )
    }

    @Test
    fun `a tuple is a record`() {
        assertError(
            "let t = (1, 2)",
            "Mezze has no tuples: group values in a record instead",
            1, 11, 1,
            "name each value — `{ first = a, second = b }` — and read one back by its name, `r.first`",
        )
    }

    @Test
    fun `a positional field is a named one`() {
        assertError(
            "let x = 1\nlet y = x.0",
            "Mezze has no tuples, so there is no positional field `.0`",
            2, 10, 2,
            "group the values in a record and read a field by its name: `{ first = a, second = b }.first`; " +
                "for an element of a list, `xs.get { index = 0 }`",
        )
    }

    @Test
    fun `the Mezze spellings still parse`() {
        val module = parser.parseParsedModule(
            """
            let a = True
            let b = a.not {}
            let c = (1 + 2)
            let r = { first = 1, second = 2 }
            let d = r.first
            let e = 1.0
            let not_this = { x: Int } -> x
            let returned = not_this { x = 1 }
            """.trimIndent(),
            "t.mz",
        )
        assertEquals(
            listOf("a", "b", "c", "r", "d", "e", "not_this", "returned"),
            module.decls.filterIsInstance<ParsedLetDecl>().map { it.variableName },
        )
    }
}
