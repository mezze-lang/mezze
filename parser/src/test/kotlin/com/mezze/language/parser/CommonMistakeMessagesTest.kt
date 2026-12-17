package com.mezze.language.parser

import com.mezze.language.parsedast.diagnostics.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The typos people make most, each said for what it is, where it is, with Mezze's own form: not
 * the parser's "Expected X but got Y" about whatever token it happened to stop on, and not a
 * record-literal error for a lambda that lost its `->`. What parses does not change; only what a
 * mistake is called.
 */
class CommonMistakeMessagesTest {

    private fun error(src: String): ParseException {
        val errors = MezzeParser().parseWithRecovery(src, "t.mz").errors
        assertEquals(1, errors.size, errors.map { "${it.line}:${it.column} ${it.errorMessage}" }.toString())
        return errors.single()
    }

    private fun assertError(src: String, code: ErrorCode, message: String, line: Int, column: Int, hint: String? = null) {
        val e = error(src)
        assertEquals(message, e.errorMessage, src)
        assertEquals(code, e.code, src)
        assertEquals(line to column, e.line to e.column, src)
        if (hint != null) assertTrue(e.hints.any { hint in it }, "$src: ${e.hints}")
    }

    @Test
    fun `a lambda without its arrow is not a record written with colons`() {
        // Both were "Record fields bind with `=`, not `:`", at the parameter.
        assertError("let f = { x: Int } x + 1\n", ErrorCode.P0101_EXPECTED_TOKEN,
            "Expected `->` after the lambda's parameters, but got 'x'", 1, 20, "`{ x: Int } -> x + 1`")
        assertError("let f = { x: Int } => x + 1\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "`=>` is not Mezze: a lambda's parameters and its body are joined by `->`", 1, 20)
        // A record literal written with `:` is still that.
        assertEquals(ErrorCode.P0129_RECORD_FIELD_USES_EQUALS, error("let r = { a: 1, b: 2 }\n").code)
    }

    @Test
    fun `an if condition with one equals sign`() {
        assertError("let f = { x: Int } -> if x = 1 then 2 else 3\n", ErrorCode.P0101_EXPECTED_TOKEN,
            "`=` does not compare: in a condition, equality is `==`", 1, 28, "`if a == b then")
    }

    @Test
    fun `elif and a missing else`() {
        assertError("let f = { x: Int } -> if x == 1 then 2 elif x == 2 then 3 else 4\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "Mezze has no `elif`: write `else if`", 1, 40)
        val e = error("let f = { x: Int } -> if x == 1 then 2\n")
        assertTrue(e.hints.any { "always has an `else`" in it }, e.hints.toString())
    }

    @Test
    fun `match arms written another language's way`() {
        assertError("let f = { x: Int } -> match x\n  1 -> 2\n  _ -> 3\n", ErrorCode.P0122_MATCH_NEEDS_IS,
            "Expected `is` after the match expression, at the end of its line", 1, 30, "`match x is`")
        assertError("let f = { x: Int } -> match x is\n  1 => 2\n  _ => 3\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "`=>` is not Mezze: an arm's pattern and its result are joined by `->`", 2, 5)
        assertError("let f = { x: Int } -> match x is\n  case 1 -> 2\n  _ -> 3\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "Mezze's match arms have no `case`: an arm starts with its pattern", 2, 3)
    }

    @Test
    fun `operators and keywords from other languages`() {
        assertError("let f = { x: Int } -> x <> 1\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "`<>` is not Mezze: not-equal is `!=`", 1, 25)
        assertError("let f = { x: Bool } -> x and x\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "Mezze has no `and` keyword: logical and is `&&`", 1, 26)
        assertError("let f = { x: Bool } -> x or x\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "Mezze has no `or` keyword: logical or is `||`", 1, 26)
        assertError("fn f(x) = x + 1\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "Mezze has no `fn` keyword: a function is a lambda bound with `let`", 1, 1, "let f = { x: Int } -> x + 1")
        assertError("def f(x):\n  return x\n", ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            "Mezze has no `def` keyword: a function is a lambda bound with `let`", 1, 1)
    }

    @Test
    fun `record types written with a value's equals sign or without commas`() {
        assertError("type P = { x = Int }\n", ErrorCode.P0117_RECORD_FIELD_MISSING_TYPE,
            "Record type field 'x' is written `x: Type`: in a type, a field takes `:`, not `=` " +
                "(`=` gives a field its value in a record literal)", 1, 14)
        assertError("type P = { x: Int y: Int }\n", ErrorCode.P0101_EXPECTED_TOKEN,
            "Missing `,` before record type field 'y'", 1, 19)
    }

    @Test
    fun `braces around a lambda's body`() {
        val e = error("let f = { x: Int } -> { x + 1 }\n")
        assertTrue(e.hints.any { "not a block" in it }, e.hints.toString())
    }

    @Test
    fun `a double-slash comment`() {
        val e = error("let a = 1 // comment\n")
        assertTrue("A comment starts with `#`" in e.errorMessage, e.errorMessage)
        assertTrue("not a valid operator" !in e.errorMessage, e.errorMessage)
    }

    @Test
    fun `double slash outside a fraction literal says where it goes, not that it is invalid`() {
        // Was "'//' is not a valid operator in Mezze" — but `1//2` is a fraction literal.
        val base = "`//` goes only inside a fraction literal, between two integer literals: `1//2`"
        assertEquals("$base. To divide, use `/`", error("let a = \"1\"//2\n").errorMessage)
        assertEquals("$base. To divide, use `/`", error("let a = x // 2\n").errorMessage)
        assertEquals("$base. A comment starts with `#`: `# like this`", error("let a = (x) // half\n").errorMessage)
        assertEquals("A fraction literal is written with no spaces around `//`: `1//2`", error("let a = 1 // 2\n").errorMessage)
        // The literal itself still parses.
        assertEquals(0, MezzeParser().parseWithRecovery("let a = 1//2\n", "t.mz").errors.size)
    }
}
