package com.mezze.language.parser

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What another language's habit is called, where, and what Mezze writes instead — built from the
 * user's own names, and as a fix ([FixHint.Suggestion], said with the hint that writes the Mezze form out) when the Mezze form is exact. Each was a generic
 * "Function calls must use {} syntax", "Missing `,`", "Expected '=' but got 'x'", "Do block is
 * empty" or the like before, and most named no Mezze at all.
 */
class ForeignHabitsTest {

    private fun errors(src: String) = MezzeParser().parseWithRecovery(src, "t.mz").errors

    /**
     * The file's ONE error: its [code], [message], place ([line], [column], [length]), first [hint],
     * and [fix] as "line:col-line:col => text" (null: no fix offered).
     */
    private fun habit(
        src: String, code: ErrorCode, message: String, line: Int, column: Int, length: Int,
        hint: String, fix: String? = null,
    ) {
        val es = errors(src)
        assertEquals(1, es.size, es.joinToString("\n") { "${it.line}:${it.column} ${it.errorMessage}" })
        val e = es.single()
        assertEquals(code, e.code, e.errorMessage)
        assertEquals(message, e.errorMessage)
        assertEquals(listOf(line, column, length), listOf(e.line, e.column, e.length), "line, column, length")
        val suggestion = e.fixHints.filterIsInstance<FixHint.Suggestion>().singleOrNull()
        // A fix is said with the hint that writes the Mezze form out, so that hint is not said again.
        assertEquals(hint, suggestion?.message ?: e.hints.first())
        assertTrue(suggestion == null || hint !in e.hints, e.hints.toString())
        assertEquals(fix, suggestion?.edits?.single()?.let { "${it.loc.startLine}:${it.loc.startCol}-${it.loc.endLine}:${it.loc.endCol} => ${it.newText}" })
        assertTrue(suggestion == null || suggestion.edits.single().loc.file == "t.mz", "the fix is placed in the file")
    }

    private val p0139 = ErrorCode.P0139_NOT_MEZZE_SYNTAX
    private val p0118 = ErrorCode.P0118_NAMED_ARGS_REQUIRED

    // ─── Declarations ───────────────────────────────────────────────────────

    @Test
    fun `class with fields is a record type`() = habit(
        "class Point {\n  x: Int\n  y: Int\n}\n",
        p0139, "Mezze has no `class`: a record type is declared with `type`", 1, 1, 11,
        "write `type Point = { x: Int, y: Int }`", "1:1-4:1 => type Point = { x: Int, y: Int }",
    )

    @Test
    fun `struct with Rust types is a record type with Mezze's`() = habit(
        "struct Point { x: i32, y: f64 }\n",
        p0139, "Mezze has no `struct`: a record type is declared with `type`", 1, 1, 12,
        "write `type Point = { x: Int, y: Float }`", "1:1-1:31 => type Point = { x: Int, y: Float }",
    )

    @Test
    fun `a Kotlin data class's constructor gives the fields`() = habit(
        "data class Point(val x: Int, val y: String)\n",
        p0139, "Mezze has no `data class`: a record type is declared with `type`", 1, 1, 16,
        "write `type Point = { x: Int, y: Str }`", "1:1-1:44 => type Point = { x: Int, y: Str }",
    )

    @Test
    fun `enum is a variant type with its cases`() = habit(
        "enum Color { RED, GREEN, BLUE }\n",
        p0139, "Mezze has no `enum`: a variant type is declared with `type`", 1, 1, 10,
        "write `type Color = | Red, Green, Blue |`", "1:1-1:31 => type Color = | Red, Green, Blue |",
    )

    @Test
    fun `interface is an ability with its methods`() = habit(
        "interface Show {\n  show(): Str\n}\n",
        p0139, "Mezze has no `interface`: shared behaviour is an `ability`", 1, 1, 14,
        "write `ability Show for 'a where { show: { it: 'a } -> Str }`",
    )

    @Test
    fun `function is a lambda bound with let, built from the header and the return`() = habit(
        "function add(a, b) {\n  return a + b\n}\n",
        p0139, "Mezze has no `function` keyword: a function is a lambda bound with `let`", 1, 1, 8,
        "write `let add = { a, b } -> a + b`; call it with named arguments: `add { a = …, b = … }`",
    )

    @Test
    fun `fn with Rust types keeps them as Mezze's`() = habit(
        "fn add(a: i32, b: i32) -> i32 {\n  a + b\n}\n",
        p0139, "Mezze has no `fn` keyword: a function is a lambda bound with `let`", 1, 1, 2,
        "write `let add = { a: Int, b: Int } -> a + b`; call it with named arguments: `add { a = …, b = … }`",
    )

    @Test
    fun `def with an indented return`() = habit(
        "def add(a, b):\n    return a + b\n",
        p0139, "Mezze has no `def` keyword: a function is a lambda bound with `let`", 1, 1, 3,
        "write `let add = { a, b } -> a + b`; call it with named arguments: `add { a = …, b = … }`",
    )

    @Test
    fun `let with Haskell's parameters before the equals`() = habit(
        "let add a b = a + b\n",
        p0139, "A function's parameters go after the `=`, in a lambda", 1, 9, 3,
        "write `let add = { a, b } -> a + b`", "1:1-1:19 => let add = { a, b } -> a + b",
    )

    @Test
    fun `var val and const are let`() {
        habit(
            "var x = 1\n", p0139, "Mezze has no `var`: a name is bound with `let`, and never changes", 1, 1, 3,
            "write `let x = 1`", "1:1-1:3 => let",
        )
        habit(
            "const limit: int = 10\n", p0139, "Mezze has no `const`: a name is bound with `let`, and never changes", 1, 1, 5,
            "write `let limit: Int = 10`", "1:1-1:5 => let",
        )
    }

    @Test
    fun `let mut is let`() = habit(
        "let main = {} -> do\n  let mut x = 1\n  x\n",
        p0139, "`let` bindings never change, so Mezze has no `let mut`", 2, 3, 7,
        "write `let x = 1`", "2:3-2:9 => let",
    )

    @Test
    fun `import from a JavaScript path is use`() = habit(
        "import { Console, println } from \"std/effects/log\"\n",
        p0139, "Mezze imports with `use`, not `import`", 1, 1, 6,
        "write `use std::effects::log::{ Console, println }`", "1:1-1:50 => use std::effects::log::{ Console, println }",
    )

    @Test
    fun `from import is use`() = habit(
        "from std.effects.log import println\n",
        p0139, "Mezze imports with `use`, not `from … import`", 1, 1, 4,
        "write `use std::effects::log::println`", "1:1-1:35 => use std::effects::log::println",
    )

    @Test
    fun `a dotted use path keeps its braces`() = habit(
        "use std.effects.log.{ Console, println }\n",
        p0139, "A module path is separated by `::`, not `.`", 1, 8, 1,
        "write `use std::effects::log::{ Console, println }`", "1:1-1:40 => use std::effects::log::{ Console, println }",
    )

    // ─── Statements ─────────────────────────────────────────────────────────

    @Test
    fun `for in is for_each on the collection, with the body`() = habit(
        "let main = {} -> do\n  for x in [1, 2, 3] do\n    show { x }\n  {}\n",
        p0139, "Mezze has no `for` loop: call `for_each` on the list (or `fold` it)", 2, 3, 3,
        "write `[1, 2, 3].for_each { f = { x } -> show { x } }`",
    )

    @Test
    fun `a C for loop is for_each over a range, ahead of its semicolons`() = habit(
        "let f = { x } -> do\n  for (int i = 0; i < 10; i++) {\n    x\n  }\n  x\n",
        p0139, "Mezze has no `for` loop: call `for_each` on the list (or `fold` it)", 2, 3, 3,
        "write `seq::range { start = 0, end = 10 }.for_each { f = { x } -> x }`",
    )

    @Test
    fun `a loop variable other than x becomes for_each's x, in the body too`() = habit(
        "let main = {} -> do\n  for n in [1, 2, 3] do\n    show { v = n }\n  {}\n",
        p0139, "Mezze has no `for` loop: call `for_each` on the list (or `fold` it)", 2, 3, 3,
        "write `[1, 2, 3].for_each { f = { x } -> show { v = x } }`",
    )

    @Test
    fun `while is a function that calls itself`() = habit(
        "let main = {} -> do\n  let i = 0\n  while i < 3 do\n    i\n  i\n",
        p0139, "Mezze has no `while` loop: repeat with a function that calls itself", 3, 3, 5,
        "e.g. `let go = { i } -> if i < 3 then go { i = i + 1 } else {}`, doing the work in the `then` branch",
    )

    @Test
    fun `try catch is a Result to match`() = habit(
        "let main = {} -> do\n  try {\n    f {}\n  } catch (e) {\n    g {}\n  }\n",
        p0139, "Mezze has no `try`/`catch`: a failure is a `Result` value you `match`", 2, 3, 3,
        "match on what the call returns: `match f {} is`, with arms `Ok { val } -> …` and `Err { error } -> …`",
    )

    @Test
    fun `throw new is an Err or the throw function`() = habit(
        "let f = { n: Int } -> if n < 0 then throw new Error(\"neg\") else n\n",
        p0139, "Mezze has no `throw` statement: return an `Err`, or call `throw { error }`", 1, 37, 5,
        "where the function returns a `Result`, write `Err { error = \"neg\" }`",
    )

    @Test
    fun `new is the value itself`() = habit(
        "type Point = { x: Int, y: Int }\nlet p = new Point { x = 1, y = 2 }\n",
        p0139, "Mezze has no `new`: a value is written as it is", 2, 9, 9,
        "write `{ x = 1, y = 2 }`", "2:9-2:34 => { x = 1, y = 2 }",
    )

    @Test
    fun `assigning to a bound name is a new binding`() = habit(
        "let main = {} -> do\n  let x = 1\n  x = 2\n  x\n",
        p0139, "`x` is already bound: a `let` binding never changes", 3, 3, 3,
        "bind the new value to a new name: `let x2 = 2`",
    )

    @Test
    fun `a binding without let gets its let`() = habit(
        "let main = {} -> do\n  x = 1\n  x\n",
        ErrorCode.P0101_EXPECTED_TOKEN, "A binding starts with `let`: write `let x = …`", 2, 3, 1,
        "write `let x = 1`", "2:3-2:3 => let x",
    )

    // ─── Operators ──────────────────────────────────────────────────────────

    @Test
    fun `plus equals is a new binding`() = habit(
        "let main = {} -> do\n  let x = 1\n  x += 1\n  x\n",
        p0139, "Mezze has no `+=`: a `let` binding never changes", 3, 5, 2,
        "bind the new value to a new name: `let x2 = x + 1`",
    )

    @Test
    fun `plus plus after a name is an increment, not concatenation`() = habit(
        "let main = {} -> do\n  let x = 1\n  x++\n  x\n",
        p0139, "Mezze has no `++`: a value never changes", 3, 3, 3,
        "bind the next value to a new name: `let x2 = x + 1`",
    )

    @Test
    fun `plus plus between strings is interpolation`() = habit(
        "let greet = { name: Str } -> \"hello \" ++ name\n",
        p0139, "Mezze has no `++`: build a string with `$( … )` inside it", 1, 39, 2,
        "write `\"hello $(name)\"`",
    )

    @Test
    fun `triple equals is double`() = habit(
        "let f = { n: Int } -> if n === 0 then 1 else 2\n",
        p0139, "Mezze has no `===`: equality is `==`", 1, 28, 3,
        "write `n == 0`; `==` compares two values of the same type, never converting either", "1:28-1:30 => ==",
    )

    @Test
    fun `fat arrow lambda is a thin one`() = habit(
        "let add = { a, b } => a + b\n",
        p0139, "`=>` is not Mezze: a lambda's parameters and body are joined by `->`", 1, 20, 2,
        "write `let add = { a, b } -> a + b`", "1:20-1:21 => ->",
    )

    @Test
    fun `a prefix minus on a name is neg`() = habit(
        "let f = { n: Int } -> -n\n",
        p0139, "Mezze has no prefix `-` for a value: negate it with `.neg {}`", 1, 23, 1,
        "write `n.neg {}`; only a number literal takes a sign: `-5`",
    )

    @Test
    fun `a bang is not`() = habit(
        "let f = { b: Bool } -> !b\n",
        p0139, "Mezze has no `!`: negate a Bool with its `.not {}` method", 1, 24, 1,
        "write `b.not {}`; `!=` is not-equal",
    )

    // ─── Comments and strings ───────────────────────────────────────────────

    @Test
    fun `double dash double slash and slash star comments are hash`() {
        habit("-- a comment\nlet x = 1\n", p0139, "`--` does not start a comment: Mezze's comments start with `#`", 1, 1, 2,
            "write `# a comment`", "1:1-1:2 => #")
        habit("// a comment\nlet x = 1\n", p0139, "Mezze's comments start with `#`, not `//`", 1, 1, 2,
            "write `# a comment`; each line of a longer comment starts with its own `#`", "1:1-1:2 => #")
        habit("/* a comment */\nlet x = 1\n", p0139, "Mezze's comments start with `#`, not `/*`", 1, 1, 2,
            "write `# a comment`; each line of a longer comment starts with its own `#`")
    }

    @Test
    fun `an f-string is a plain string with dollar parens`() = habit(
        "let greet = { name: Str } -> f\"hello {name}\"\n",
        p0139, "Mezze has no `f\"…\"` strings: any string interpolates with `$( … )`", 1, 30, 15,
        "write `\"hello $(name)\"`", "1:30-1:44 => \"hello $(name)\"",
    )

    @Test
    fun `a JavaScript template string is a Mezze string`() = habit(
        "let greet = { name: Str } -> `hello \${name}`\n",
        p0139, "Mezze puts a value into a string with `$( … )`, not `\${ … }`", 1, 37, 1,
        "write `\"hello $(name)\"`; Mezze's strings are in double quotes",
    )

    // ─── Control flow ───────────────────────────────────────────────────────

    @Test
    fun `match with is match is`() = habit(
        "type C = | Red, Green |\nlet f = { c: C } -> match c with\n  Red -> 1\n  Green -> 2\n",
        p0139, "Mezze's `match` is written with `is`, not `with`", 2, 29, 4,
        "write `match c is`, then each arm on its own line: `pattern -> result`", "2:29-2:32 => is",
    )

    @Test
    fun `a leading bar on an arm`() = habit(
        "type C = | Red, Green |\nlet f = { c: C } -> match c is\n  | Red -> 1\n  | Green -> 2\n",
        p0139, "A match arm has no leading `|`: it starts with its pattern", 3, 3, 1,
        "write `Red -> 1`; `|` only joins alternatives in one arm: `Red | Green -> …`", "3:3-3:3 => ",
    )

    @Test
    fun `star as a catch-all pattern`() = habit(
        "let f = { n: Int } -> match n is\n  0 -> \"zero\"\n  * -> \"other\"\n",
        p0139, "Mezze's catch-all pattern is `_`, not `*`", 3, 3, 1,
        "write `_ -> …` as the last arm", "3:3-3:3 => _",
    )

    @Test
    fun `a pattern with parentheses names the fields the file declares`() = habit(
        "type S = | Shipped { days: Int }, Queued |\nlet f = { s: S } -> match s is\n  Shipped(d) -> d\n  Queued -> 0\n",
        p0139, "A pattern names a case's fields in braces: `Shipped { … }`, not `Shipped( … )`", 3, 3, 10,
        "write `Shipped { days = d }`", "3:3-3:12 => Shipped { days = d }",
    )

    @Test
    fun `if with a colon`() = habit(
        "let sign = { n: Int } -> if n > 0: 1 else: 0\n",
        p0139, "Mezze's `if` takes `then`, not `:`", 1, 34, 1,
        "write `if n > 0 then … else …`; `else` is required, as an `if` is an expression", "1:34-1:34 =>  then",
    )

    @Test
    fun `if with braces`() = habit(
        "let sign = { n: Int } -> if n > 0 { 1 } else { 0 }\n",
        p0139, "An `if` takes no braces: write `if … then … else …`", 1, 35, 1,
        "write `if n > 0 then 1 else 0`; both branches are expressions, and `else` is required",
    )

    // ─── Types ──────────────────────────────────────────────────────────────

    @Test
    fun `angle-bracket type arguments`() = habit(
        "type P = { xs: Map<String, List<Int>> }\n",
        p0139, "Mezze writes a type's arguments after its name, without `< >`", 1, 19, 19,
        "write `Map Str (List Int)`", "1:16-1:37 => Map Str (List Int)",
    )

    @Test
    fun `a Java array type`() = habit(
        "let f = { xs: Int[] } -> xs\n",
        p0139, "A list type is written with the brackets around it: `[Int]`", 1, 18, 2,
        "write `[Int]`", "1:15-1:19 => [Int]",
    )

    @Test
    fun `a C parameter, type first`() = habit(
        "let f = { int x } -> x + 1\n",
        p0139, "A parameter's name comes first, then its type: `x: Int`", 1, 11, 5,
        "write `{ x: Int }`", "1:11-1:15 => x: Int",
    )

    @Test
    fun `lambda parameters in parentheses`() = habit(
        "let add = (a, b) -> a + b\n",
        p0139, "A lambda's parameters go in braces, not parentheses: `{ a, b } -> …`", 1, 11, 6,
        "write `{ a, b } -> …`; a call then names them: `f { a = …, b = … }`", "1:11-1:16 => { a, b }",
    )

    @Test
    fun `a lambda's one parameter without braces`() = habit(
        "let ys = [1, 2].map { f = x -> x + 1 }\n",
        p0139, "A lambda's parameters go in braces: `{ x } -> …`", 1, 27, 1,
        "write `f = { x } -> …`; even one parameter is a record of one field", "1:27-1:27 => { x }",
    )

    @Test
    fun `a backslash lambda`() = habit(
        "let ys = [1, 2].map { f = \\x -> x + 1 }\n",
        p0139, "Mezze's lambdas have no `\\`: the parameters go in braces", 1, 27, 1,
        "write `{ x } -> x + 1`",
    )

    // ─── Calls and records ──────────────────────────────────────────────────

    @Test
    fun `a call with parentheses names the arguments the file declares`() = habit(
        "let add = { a, b } -> a + b\nlet x = add(1, 2)\n",
        p0118, "A call's arguments go in braces, by name, not in `( )`", 2, 12, 6,
        "write `add { a = 1, b = 2 }`", "2:9-2:17 => add { a = 1, b = 2 }",
    )

    @Test
    fun `a JS forEach's arrow parameter becomes for_each's x, in the body too`() {
        val e = errors("let main = {} -> do\n  [1, 2].forEach(n => show { v = n })\n  {}\n").first()
        val written = e.fixHints.filterIsInstance<FixHint.Suggestion>().singleOrNull()?.message ?: e.hints.first()
        assertEquals("write `[1, 2].for_each { f = { x } -> show { v = x } }`", written)
    }

    @Test
    fun `a Haskell call names the arguments the file declares`() = habit(
        "let add = { a, b } -> a + b\nlet x = add 1 2\n",
        p0118, "A call's arguments go in braces, by name: `add { … }`", 2, 13, 3,
        "write `add { a = 1, b = 2 }`", "2:9-2:15 => add { a = 1, b = 2 }",
    )

    @Test
    fun `a call of a function the file does not declare never shows a token kind`() {
        val e = errors("let main = {} -> println \"hello\"\n").single()
        assertEquals(p0118, e.code)
        assertEquals("A call's arguments go in braces, by name: `println { … }`", e.errorMessage)
        assertEquals(listOf("write `println { <name> = \"hello\" }`", "`<name>` stands for the name `println` gives its parameter"), e.hints)
        assertTrue(e.hints.none { "string" in it || "expression" in it }, e.hints.toString())
    }

    @Test
    fun `a constructor with parentheses`() {
        habit("let x = Some(3)\n", p0118, "A constructor's fields go in braces, by name: `Some { … }`", 1, 13, 3,
            "write `Some { val = 3 }`", "1:9-1:15 => Some { val = 3 }")
        habit("let x = None()\n", p0118, "`None` has no fields: write it on its own, `None`", 1, 13, 2,
            "write `None`", "1:9-1:14 => None")
    }

    @Test
    fun `a method with parentheses, by its Mezze name`() {
        habit("let s = 3.toString()\n", p0118, "A call's arguments go in braces, by name, not in `( )`", 1, 19, 2,
            "write `3.to_str {}`", "1:9-1:20 => 3.to_str {}")
        habit("let f = { xs } -> xs.length()\n", p0118, "A call's arguments go in braces, by name, not in `( )`", 1, 28, 2,
            "write `xs.size {}`", "1:19-1:29 => xs.size {}")
    }

    @Test
    fun `a call's arguments with colons`() = habit(
        "let add = { a, b } -> a + b\nlet x = add { a: 1, b: 2 }\n",
        ErrorCode.P0129_RECORD_FIELD_USES_EQUALS, "Record fields bind with `=`, not `:`: write `a = 1`", 2, 16, 1,
        "bind the field with `=`", "2:16-2:16 =>  =",
    )

    @Test
    fun `positional arguments in braces`() = habit(
        "let add = { a, b } -> a + b\nlet x = add { 1, 2 }\n",
        p0118, "Each argument is passed by name: `add { name = value }`", 2, 15, 1,
        "write `add { a = 1, b = 2 }`", "2:13-2:20 => { a = 1, b = 2 }",
    )

    @Test
    fun `a dictionary literal`() = habit(
        "let d = { \"a\": 1, \"b\": 2 }\n",
        p0139, "A record's field names are not quoted: `a = …`", 1, 11, 3,
        "for a record, write `{ a = 1, b = 2 }`",
    )

    @Test
    fun `return names the whole expression it returns`() {
        val e = errors("let add = { a, b } -> return a + b\n").single()
        assertEquals(p0139, e.code)
        assertTrue(e.hints.single().startsWith("write `a + b` on its own"), e.hints.single())
        assertTrue("`return { val = a + b }`" in e.hints.single(), e.hints.single())
    }

    @Test
    fun `every syntax error has a code`() {
        for (src in listOf("let x = 1 +\n", "let x = (1\nlet y = 2\n", "let = 3\n", "type = 1\n", "let f = { x } -> x x x\n")) {
            for (e in errors(src)) assertTrue(e.code != ErrorCode.UNCATEGORIZED, "$src: ${e.errorMessage}")
        }
    }
}
