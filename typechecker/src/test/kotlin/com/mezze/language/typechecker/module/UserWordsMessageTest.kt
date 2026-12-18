package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A type error said in the program's words: a short headline naming the user's field, case, method or arm, what was
 * expected and what was found, types written as the program writes them — never the solver's (`'a`, "content hash",
 * "distinct declarations", an ability's name for an operator, a field path nested in parentheses). Detail and the fix
 * go in hints, as code to paste. Each case is a mistake the mutation audit found worded in the solver's terms.
 */
class UserWordsMessageTest {

    @TempDir
    lateinit var project: Path

    @BeforeEach
    fun setUp() { TypeChecker.clearCache(); ModuleResolver.clearCache() }

    @AfterEach
    fun tearDown() { TypeChecker.clearCache() }

    /** The one error [src] is reported with. */
    private fun rejected(src: String): TypeChecker.TypeCheckError {
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        val f = r as? TypeChecker.TypeCheckResult.Failure ?: error("expected a rejection of\n$src\ngot $r")
        assertEquals(1, f.errors.size, "one error: ${f.errors.map { it.message }}")
        return f.errors.single()
    }

    /** [e] is over the [nth] [snippet] on line [line] of [src] (lines and columns from 1, the end inclusive). */
    private fun assertAt(e: TypeChecker.TypeCheckError, src: String, line: Int, snippet: String, nth: Int = 1) {
        val text = src.lines()[line - 1]
        var at = -1
        repeat(nth) { at = text.indexOf(snippet, at + 1) }
        check(at >= 0) { "no $snippet on line $line" }
        val loc = e.loc!!
        assertEquals(listOf(line, at + 1, line, at + snippet.length), listOf(loc.startLine, loc.startCol, loc.endLine, loc.endCol), "the place of: ${e.message}")
    }

    private fun assertHint(e: TypeChecker.TypeCheckError, hint: String) =
        assertTrue(hint in e.hints, "hint `$hint` among ${e.hints}")

    // ---- cluster 1: no solver words ----

    @Test
    fun `an arm whose type makes an operator's result another type names the operator, not its ability`() {
        val src = "type Tree 'a = | Leaf, Node { left: Tree 'a, val: 'a, right: Tree 'a } |\n\n" +
            "let size = { tree } -> match tree is\n  Leaf -> \"0\"\n  Node { left, right, ... } -> size { tree = left } + 1 + size { tree = right }\n"
        val e = rejected(src)
        assertEquals(ErrorCode.V0408_NO_IMPLEMENTATION, e.code)
        assertEquals("this `+` does not give Str, but Str is needed here", e.message)
    }

    @Test
    fun `a case of another type in a match names that type and the case meant`() {
        val src = "use std::effects::log::{ Console, println }\n\n" +
            "let parse_age = { s } -> if s == \"\" then Err { error = \"empty\" } else Ok { val = s.size {} }\n\n" +
            "let main = {} -> perform Console in do\n  match parse_age { s = \"abc\" } is\n" +
            "    Ok { val } -> println { msg = \"len \$(val.to_str {})\" }\n    Error { error } -> println { msg = error }\n"
        val e = rejected(src)
        assertEquals("`Error` is a case of `LogLevel`, not of `Result` — did you mean `Err`?", e.message)
        assertHint(e, "`Result`'s cases are `Err`, `Ok`")
    }

    @Test
    fun `a callback reading a misspelled field says the type has no such field, flat`() {
        val src = "type Item = { name: Str }\nlet keep = { xs: [Item], p: { x: Item } -> Bool } -> xs.filter { p }\n" +
            "let r = keep { xs = [{ name = \"a\" }], p = { x } -> x.nname == \"a\" }\n"
        val e = rejected(src)
        assertTrue(!e.message.contains("type mismatch") && !e.message.contains("("), e.message)
    }

    // ---- cluster 4: constructor payloads and list elements, at the field ----

    @Test
    fun `a constructor's field of the wrong type is that field's`() {
        val src = "type Shape = | Circle { r: Float }, Rect { w: Float, h: Float } |\n\nlet c = Circle { r = \"2.0\" }\n"
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`r` of `Circle` must be Float, but this is Str", e.message)
        assertAt(e, src, 3, "\"2.0\"")
    }

    @Test
    fun `a list element's field of the wrong type is that field's`() {
        val src = "type Item = { item: Str, qty: Int, price: Int }\n\n" +
            "let items: [Item] = [{ item = \"a\", qty = 1, price = 2 }, { item = \"b\", qty = \"2\", price = 3 }]\n"
        val e = rejected(src)
        assertEquals("`qty` must be Int, but this is Str", e.message)
        assertAt(e, src, 3, "\"2\"")
    }

    @Test
    fun `a list element missing a field names the field`() {
        val src = "type User = { id: Int, name: Str, email: Str }\n\n" +
            "let users: [User] = [{ id = 1, name = \"ana\", email = \"a@x\" }, { id = 2, name = \"bo\" }]\n"
        val e = rejected(src)
        assertEquals("this element has no field `email`", e.message)
        assertHint(e, "`User` has `id`, `name`, `email`")
    }

    @Test
    fun `a constructor given a field it has not is reported at that field`() {
        val src = "type Tree = | Leaf, Node { left: Tree, val: Int, right: Tree } |\n\nlet t = Node { left = Leaf, val = 1, right = Leaf, extra = 2 }\n"
        val e = rejected(src)
        assertEquals(ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY, e.code)
        assertEquals("`Node` has no field `extra`", e.message)
        assertAt(e, src, 3, "extra = 2")
    }

    @Test
    fun `a constructor missing a field says which and how to add it`() {
        val src = "type Tree = | Leaf, Node { left: Tree, val: Int, right: Tree } |\n\nlet t = Node { left = Leaf, val = 1 }\n"
        val e = rejected(src)
        assertEquals("`Node` needs `right`, which this does not give", e.message)
        assertHint(e, "`Node` takes `left`, `right`, `val`: add `right = …`")
    }

    // ---- cluster 5: a misspelled method is a method, with the one meant ----

    @Test
    fun `a misspelled method names the receiver's type and the method meant`() {
        val src = "let n = [1, 2].sizee {}\n"
        val e = rejected(src)
        assertEquals("`Seq` has no method `sizee` — did you mean `size`?", e.message)
    }

    @Test
    fun `length read off a list is its size`() {
        val src = "let n = [1, 2].length\n"
        val e = rejected(src)
        assertEquals("`Seq` has no field `length` — did you mean `.size {}`?", e.message)
    }

    @Test
    fun `a misspelled method of Int names the one meant`() {
        val src = "let s = 3.tostr {}\n"
        val e = rejected(src)
        assertEquals("`Int` has no method `tostr` — did you mean `to_str`?", e.message)
    }

    @Test
    fun `unwrap on a Result says to match it`() {
        val src = "let x = Ok { val = 3 }.unwrap {}\n"
        val e = rejected(src)
        assertEquals("`Result` has no method `unwrap`", e.message)
        assertTrue(e.hints.any { it.contains("match x is Err { error } -> … Ok { val } -> …") }, e.hints.toString())
    }

    // ---- cluster 10: fixes as code ----

    @Test
    fun `a number written as text where an Int is taken says to drop the quotes`() {
        val src = "let double = { n: Int } -> n * 2\nlet x = double { n = \"4\" }\n"
        val e = rejected(src)
        assertEquals("`n` must be Int, but this is Str", e.message)
        assertHint(e, "`\"4\"` is text; write the number without quotes: `4`")
    }

    @Test
    fun `text where an Int is taken names the stdlib's parse`() {
        val src = "let double = { n: Int } -> n * 2\nlet f = { s: Str } -> double { n = s }\n"
        val e = rejected(src)
        assertHint(e, "to read an Int from text, use `int::from_str { s = s }` (with `use std::int`) — the result is an `Option Int`, so match the result: `match … is Some { val } -> val, None -> …`")
    }

    @Test
    fun `an Int where text is taken says to_str`() {
        val src = "let greet = { name: Str } -> \"hi \$(name)\"\nlet f = { n: Int } -> greet { name = n }\n"
        val e = rejected(src)
        assertHint(e, "make a Str of the value: `n.to_str {}`")
    }

    @Test
    fun `an Option where its value is taken shows the match`() {
        val src = "let double = { n: Int } -> n * 2\nlet first = { xs: [Int] } -> xs.first {}\nlet n = double { n = first { xs = [1, 2] } }\n"
        val e = rejected(src)
        assertHint(e, "`first { … }` is an Option, not the value inside it: take the value out first — `match first { … } is Some { val } -> val, None -> …`")
    }

    @Test
    fun `a call where a function is taken says to pass a function`() {
        val src = "let run = { f: {} -> Int } -> f {}\nlet size = { s: Str } -> s.size {}\nlet n = run { f = size { s = \"x\" } }\n"
        val e = rejected(src)
        assertEquals("`f` must be {} -> Int, but this is Int", e.message)
        assertHint(e, "pass a function that makes the call, so it runs later: `{} -> size { … }`")
    }
}
