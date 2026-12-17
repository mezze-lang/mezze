package com.mezze.language.parser

import com.mezze.language.parsedast.diagnostics.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The error messages that real programs with one token deleted, duplicated, swapped or inserted
 * got wrong (found by `tools/ErrorMutationHarness`): each is said where the mistake is, in
 * Mezze's words, once. Each input is the smallest that showed it. What parses does not change.
 */
class MutatedProgramMessagesTest {

    private fun errors(src: String): List<ParseException> = MezzeParser().parseWithRecovery(src, "t.mz").errors

    private fun error(src: String): ParseException {
        val errors = errors(src)
        assertEquals(1, errors.size, errors.map { "${it.line}:${it.column} ${it.errorMessage}" }.toString())
        return errors.single()
    }

    private fun assertError(src: String, message: String, line: Int, column: Int, hint: String? = null) {
        val e = error(src)
        assertEquals(message, e.errorMessage, src)
        assertEquals(line to column, e.line to e.column, src)
        if (hint != null) assertTrue(e.hints.any { hint in it }, "$src: ${e.hints}")
    }

    // ── A failure the parser passed over is the error when nothing else reads the tokens ──

    @Test
    fun `broken call arguments are the error, not the token before their brace`() {
        // Was "Expected 'else' but got '{'" at the `{` of the arguments.
        assertError(
            "let x = if c then one_of { xs = [0, 1], def = 0 else 1\n",
            "Expected `,` or `}` after the field `def`, but got 'else'", 1, 49,
        )
    }

    @Test
    fun `a broken list element is the error, not the list`() {
        // Was "Expected ',' between seq elements or ']' to close seq, but got '{'" at the element's `{`.
        assertError(
            "let xs = [{ item = \"z\", qty = in 5 }, { item = \"y\", qty = 3 }]\n",
            "Expected an expression, but got 'in'", 1, 31,
        )
    }

    @Test
    fun `a broken first method of an impl is the error, not the impl's brace`() {
        // Was "Expected '}' but got 'into'" at the method's name.
        assertError(
            "impl Into Str for Bool where {\n  into = { it } -> if it then \"a\"  \"b\"\n}\n",
            "Expected 'else' but got string", 2, 36,
        )
    }

    // ── Operations ──

    @Test
    fun `an operation's parameters without the arrow are said where the arrow goes`() {
        // Were "Expected '}' to close effect declaration 'Args'. Make sure all effect operations are
        // properly formatted: …" at the operation's name, and "Ability operation 'default' must have
        // a function type like …" at its `{`.
        assertError(
            "effect Args where {\n  argv: {}  [Str] <Args>\n}\n",
            "Expected `->` and the return type after the parameters of effect operation 'argv', but got '['", 2, 13,
            "`argv: { params } -> ReturnType <EffectName>`",
        )
        assertError(
            "ability Default for 'a where {\n  default: {}  'a\n}\n",
            "Expected `->` and the return type after the parameters of ability operation 'default', but got ''a'", 2, 16,
        )
    }

    @Test
    fun `an operation block says what goes in it`() {
        // Were "Expected '}' but got '{'" and "Expected identifier but got '='".
        assertError(
            "ability Eq for 'a where { {\n  eq: { it: 'a } -> Bool\n}\n",
            "Expected a method (`name: { param: Type } -> ReturnType`) or `}`, but got '{'", 1, 27,
        )
        assertError(
            "ability Eq for 'a where {\n  eq: { it: 'a } -> Bool,\n  = ne: { it: 'a } -> Bool\n}\n",
            "Expected a method (`name: { param: Type } -> ReturnType`) or `}`, but got '='", 3, 3,
        )
    }

    @Test
    fun `a method whose lambda lost its arrow says so`() {
        // Was "Expected '}' but got 'if'".
        assertError(
            "impl Into Str for Bool where {\n  into = { it }  if it then \"a\" else \"b\"\n}\n",
            "Expected `,` or `}` after the method, but got 'if'", 2, 18,
            "the `->` is missing",
        )
        // The missing-comma message gains the same hint when braces come just before.
        assertError(
            "impl Cwd for Real where {\n  change = { path }  native { path = path },\n  path = {} -> 1\n}\n",
            "Missing ',' between effect impl operations. Operations must be comma-separated.", 2, 22,
            "the `->` is missing",
        )
    }

    // ── Records, record types, lambda parameters, imports ──

    @Test
    fun `a record field without its equals or comma says which`() {
        // Was "Expected '}' but got 'it'".
        assertError(
            "let f = { it } -> g { l  it, r = r }\n",
            "Expected `,` or `}` after the field `l`, but got 'it'", 1, 26, "write `l = …`",
        )
    }

    @Test
    fun `two fields without a comma between them say the comma is missing`() {
        // Was "Function calls must use {} syntax. Instead of 'l r', use 'l { ... }' with named arguments."
        assertError(
            "let f = { l, r } -> g { l = l r = r }\n",
            "Missing `,` before `r = …`", 1, 31,
        )
    }

    @Test
    fun `a record type left open names its last field and where it opened`() {
        // Was "Expected '}' to close record type, but got '='. Record type format: { field: Type }".
        assertError(
            "let to_set: { d: Deque 'a  with Ord 'a -> Set 'a = { d } -> d\n",
            "Expected `,` or `}` after the record type field `d`, but got '='", 1, 50,
            "the record type's `{` is at line 1, column 13",
        )
    }

    @Test
    fun `a record with no field where one goes says so, and a lambda without parameters is shown`() {
        // Was "Expected identifier but got '->'".
        assertError(
            "let x = g { weight = 15, gen = { -> 1 } }\n",
            "Expected a field name or `}` in the record, but got '->'", 1, 34, "`{} -> …`",
        )
    }

    @Test
    fun `lambda parameters say what may follow`() {
        // Was "Expected '}' but got 'ctx'".
        assertError(
            "let f = { it, entries ctx } -> 1\n",
            "Expected `,` or `}` after `entries` in the lambda's parameters, but got 'ctx'", 1, 23,
        )
        // A record that is read as parameters because of an `->` after it points at that `->`.
        assertError(
            "let x = dedup { xs = xs, eq = { a, b } } -> a == b }\n",
            "Expected `,` or `}` after `xs` in the lambda's parameters, but got '='", 1, 20,
            "the `->` at line 1, column 42",
        )
    }

    @Test
    fun `an import list and a module path say what goes there`() {
        // Were "Expected '}' but got …" and "Expected identifier but got …".
        assertError(
            "use std::nat::{ A B }\n",
            "Expected `,` or `}` after `A` in the list of imports, but got 'B'", 1, 19,
        )
        assertError("use std::nat::{ { Nat }\n", "Expected a name to import or `}`, but got '{'", 1, 17)
        assertError("use std:: ::nat\n", "Expected a module name or `{ … }` after `::`, but got '::'", 1, 11)
        assertError("use then std::nat\n", "Expected a module path after `use`, but got 'then'", 1, 5)
    }

    @Test
    fun `no type where a type goes says a type, not the first kind tried`() {
        // Was "Expected '[' but got '}'": the seq type is only the first kind the parser tries.
        assertError(
            "ability Ord for 'a where {\n  lt: { it: 'a, r:  } -> Bool\n}\n",
            "Expected a type, but got '}'", 2, 21,
        )
    }

    // ── Declarations ──

    @Test
    fun `a let without its equals says what it follows`() {
        // Were "Expected '=' but got '{'" and "Expected '=' but got 'Int'".
        assertError(
            "let main  {} -> 2\n",
            "Expected `=` (or `: Type`) after the name the `let` binds, but got '{'", 1, 11,
        )
        assertError(
            "let f: { x: Int }  Int = { x } -> x\n",
            "Expected `=` after the type annotation, but got 'Int'", 1, 20,
            "its `->` and return type are missing",
        )
    }

    @Test
    fun `a declaration word without its name says whose name`() {
        // Was "Expected identifier but got 'for'".
        assertError(
            "ability  for 'a where {\n  eq: { it: 'a } -> Bool\n}\n",
            "Expected the ability's name after `ability`, but got 'for'", 1, 10,
        )
    }

    @Test
    fun `pub before something that is not a declaration says what pub goes before`() {
        // Was "Expected 'effect' but got 'pub'": the first kind of declaration the parser tried.
        assertError("pub pub let x = 1\n", "Expected `let`, `type`, `newtype` or `use` after `pub`, but got 'pub'", 1, 5)
    }

    @Test
    fun `the whole-file parse names every declaration, not the last one tried`() {
        // `parseParsedModule` said "Expected 'effect' but got '.'".
        val e = runCatching { MezzeParser().parseParsedModule("let x = 3.") }.exceptionOrNull() as ParseException
        assertEquals("Expected a declaration (`let`, `type`, `newtype`, `effect`, `ability`, `impl` or `use`), but got '.'", e.errorMessage)
    }

    // ── Blocks ──

    @Test
    fun `a closer after a let in a do block is said there`() {
        // Was "Do block must end with a result expression, not the 'let slow = ...' statement" at
        // the `let`, with a hint that line 2 is indented less than the block (it is line 2 itself).
        val e = error("let f = {} -> do\n  let slow = g { f = 1 } }\n  slow\n")
        assertEquals(ErrorCode.P0112_DO_BLOCK_LAST_STATEMENT_IS_LET, e.code)
        assertEquals("Unexpected `}` after the `let slow = …` statement: it ends the `do` block, which then has no result", e.errorMessage)
        assertEquals(2 to 26, e.line to e.column)
    }

    @Test
    fun `a dot with no name after it says so`() {
        // Was "Do block must end with a result expression" at the `.`.
        assertError(
            "let main = {} -> do\n  let slow = 1\n  for_each. { f = 2 }\n",
            "Expected a field or method name after `.`, but got '{'", 3, 13,
        )
    }

    @Test
    fun `perform without in says the in is missing`() {
        // Was "Expected '{' but got 'safe_div'".
        assertError(
            "let bad = perform ExceptionToResult  safe_div { a = 10, b = 0 }\n",
            "Expected `in` after the performer `ExceptionToResult`, but got 'safe_div'", 1, 38,
        )
    }

    @Test
    fun `broken arguments of a match's scrutinee are not called braces around the arms`() {
        // Was "Expected `is` after the match expression. Mezze match syntax does NOT use `{ ... }` braces".
        assertError(
            "let x = match eval { source  \"6\" }.int {} is\n  _ -> 1\n",
            "Expected `,` or `}` after the field `source`, but got string", 1, 30,
        )
        // Real braces around arms keep their message.
        assertEquals(ErrorCode.P0122_MATCH_NEEDS_IS, error("let x = match y { Some -> 1 }\n").code)
    }

    // ── Brackets left open ──

    @Test
    fun `the bracket left open is the one the indentation says, not the block's`() {
        // Was "This `{` is never closed" at the impl's own `{` (1:30), whose `}` the call took.
        val e = error("impl Into Str for Bool where {\n  not = { it } -> f { a = 1 ,\n  other = {} -> 1\n}\n")
        assertEquals(ErrorCode.P0140_UNCLOSED_DELIMITER, e.code)
        assertEquals(2 to 21, e.line to e.column)
        assertTrue(e.hints.single().contains("the `}` at line 4, column 1 lines up with an outer bracket"), e.hints.toString())
    }

    // ── One mistake, one error; the declarations after it are read ──

    @Test
    fun `a thrown error ends its declaration, not the file`() {
        // `f x` throws P0118 from deep in the expression parser; recovery used to stop there, so
        // the second broken declaration was never reported and the third was lost.
        val r = MezzeParser().parseWithRecovery("let a = f x\nlet b = g y\nlet c = 1\n", "t.mz")
        assertEquals(listOf(1, 2), r.errors.map { it.line }, r.errors.map { it.errorMessage }.toString())
        assertTrue(r.errors.all { it.code == ErrorCode.P0118_NAMED_ARGS_REQUIRED })
        assertEquals(1, r.module.decls.size)
    }
}
