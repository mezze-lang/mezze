package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * What a reader is told about a call, a record, a pattern, a branch or an impl that does not fit: what was asked and what
 * was given, the right way round, named by the field, arm or branch the program writes — at that sub-expression, never
 * the whole call or the `match` keyword. The model is a plain call's argument ([ArgumentMismatchTest]).
 */
class CallAndBranchMessageTest {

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

    private val log = "effect Log where {\n  log: { msg: Str } -> {} <Log>\n}\n"

    @Test
    fun `an effect operation's argument of the wrong type is that argument's`() {
        val src = log + "let main = {} -> Log.log { msg = 1 }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`msg` must be Str, but this is Int", e.message)
        assertEquals(listOf("`Log.log` takes `msg` as Str"), e.hints)
        assertAt(e, src, 4, "1")
    }

    @Test
    fun `an effect operation's misspelled argument names the one it takes`() {
        val src = log + "let main = {} -> Log.log { mgs = \"x\" }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0203_RECORD_EXTRA_FIELDS, e.code)
        assertEquals("`Log.log` takes `msg`, not `mgs`", e.message)
        assertAt(e, src, 4, "mgs")
    }

    @Test
    fun `a field written over in a spread keeps its type`() {
        val src = "let r = { a = 1 }\nlet s = { ...r, a = \"x\" }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`a` must be Int, as in the record spread, but this is Str", e.message)
        assertAt(e, src, 2, "\"x\"")
    }

    @Test
    fun `a match arm of another type than the arms before it`() {
        val src = "let m = { x: Int } -> match x is\n  1 -> \"a\"\n  2 -> 3\n  _ -> \"c\""
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("this arm is Int, but the arms before it are Str", e.message)
        assertAt(e, src, 3, "3")
    }

    @Test
    fun `a match arm that is a block is placed at the block's result`() {
        val src = "let m = { x: Int } -> match x is\n  1 -> \"a\"\n  _ -> do\n    let y = 1\n    y"
        val e = rejected(src)
        assertEquals("this arm is Int, but the arms before it are Str", e.message)
        assertAt(e, src, 5, "y")
    }

    @Test
    fun `an else branch of another type than the then branch`() {
        val src = "let m = { a: Int } -> if a > 0 then \"pos\" else 0"
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("the `else` branch is Int, but the `then` branch is Str", e.message)
        assertAt(e, src, 1, "0", nth = 2)
    }

    @Test
    fun `a constructor pattern naming a field the payload does not have`() {
        val src = "let m = { x: Option Int } -> match x is\n  Some { v } -> v\n  None -> 0"
        val e = rejected(src)
        assertEquals(ErrorCode.T0205_FIELD_NOT_FOUND, e.code)
        assertEquals("`Some` has field `val`, not `v`", e.message)
        assertEquals(listOf("write `Some { val }`, or `Some { val = v }` to name it `v`"), e.hints)
        assertAt(e, src, 2, "Some { v }")
    }

    @Test
    fun `a method's misspelled argument names the one it takes`() {
        val src = "let g = { x: Int } -> x\nlet y = [1].map { g = g }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0203_RECORD_EXTRA_FIELDS, e.code)
        assertEquals("`map` takes `f`, not `g`", e.message)
        assertAt(e, src, 2, "g")
    }

    @Test
    fun `a method's argument of the wrong type is that argument's`() {
        val src = "let y = [1].map { f = 3 }"
        val e = rejected(src)
        assertEquals("`f` must be a function taking `{ x: Int }`, but this is Int", e.message)
        assertAt(e, src, 1, "3")
    }

    // ---- a call is named by what its receiver is, never by how it is spelled ----

    @Test
    fun `a constructor value's method is named as the method, not as an operation of the constructor`() {
        // `None` is a value: its `map` is the method's, though it is spelled with a capital as an effect is.
        val src = "let y = None.map {}"
        val e = rejected(src)
        assertEquals(ErrorCode.T0202_RECORD_MISSING_FIELDS, e.code)
        assertEquals("`map` needs `f`, which this call does not give", e.message)
        assertEquals(listOf("`map` takes `f`: pass `f = …`"), e.hints)
        assertAt(e, src, 1, "{}")
    }

    @Test
    fun `a constructor value's method with a misspelled argument is named as the method`() {
        val src = "let y = None.map { g = 1 }"
        val e = rejected(src)
        assertEquals("`map` takes `f`, not `g`", e.message)
        assertAt(e, src, 1, "g")
    }

    @Test
    fun `an operation called through a type's name is named as the program wrote it`() {
        // `P.eq { it = p, … }` is typed as `p.eq { … }`; it is still the call `P.eq` the program wrote.
        val src = "type P = { a: Int }\nlet b = P.eq { it = { a = 1 }, x = 2 }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0203_RECORD_EXTRA_FIELDS, e.code)
        assertEquals("`P.eq` takes `r`, not `x`", e.message)
        assertAt(e, src, 2, "x")
    }

    @Test
    fun `an effect operation performed by its qualified name is named as the operation`() {
        val src = log + "let main = {} -> perform Log::log { mgs = \"x\" }"
        val e = rejected(src)
        assertEquals("`Log.log` takes `msg`, not `mgs`", e.message)
        assertAt(e, src, 4, "mgs")
    }

    @Test
    fun `an ability operation written as a method is worded as a method call, not as the operator it backs`() {
        // `1.add { … }` is the operation `+` stands for, written out: its arguments are the program's own, by name.
        val src = "let y = 1.add { q = 2 }"
        val e = rejected(src)
        assertEquals("`add` takes `r`, not `q`", e.message)
        assertAt(e, src, 1, "q")
    }

    // ---- an operator is worded as the operator wherever it is written ----

    private val plusStr = "Cannot use '+' on Int and Str: `Int + …` takes Float, Int or Nat on the right, and the right side is Str."

    @Test
    fun `an operator inside a method's callback argument is the operator's fault`() {
        val src = "let y = [1].map { f = { x } -> x + \"a\" }"
        val e = rejected(src)
        assertEquals(plusStr, e.message)
        assertAt(e, src, 1, "\"a\"")
    }

    @Test
    fun `an operator inside an interpolation is the operator's fault`() {
        val src = "let s = { a: Int } -> \"v \$(a + \"x\")\""
        val e = rejected(src)
        assertEquals(plusStr, e.message)
        assertAt(e, src, 1, "\"x\"")
    }

    @Test
    fun `an operator whose left side is an if is the operator's fault, not the if's`() {
        val src = "let s = { a: Int } -> (if a > 0 then 1 else 2) + \"x\""
        val e = rejected(src)
        assertEquals(plusStr, e.message)
        assertAt(e, src, 1, "\"x\"")
    }

    @Test
    fun `an operator nested in another operator's right side is the inner one's fault`() {
        val src = "let s = { a: Int } -> a * (a + \"x\")"
        val e = rejected(src)
        assertEquals(plusStr, e.message)
        assertAt(e, src, 1, "\"x\"")
    }

    @Test
    fun `a method called without an argument it needs`() {
        val src = "let xs = [1, 2]\nlet y = xs.map {}"
        val e = rejected(src)
        assertEquals(ErrorCode.T0202_RECORD_MISSING_FIELDS, e.code)
        assertEquals("`map` needs `f`, which this call does not give", e.message)
        assertAt(e, src, 2, "{}")
    }

    @Test
    fun `a function's misspelled argument names the one it takes`() {
        val src = "let f = { a: Int } -> a\nlet y = f { b = 1 }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0203_RECORD_EXTRA_FIELDS, e.code)
        assertEquals("`f` takes `a`, not `b`", e.message)
        assertEquals(listOf("`f` takes `a`"), e.hints)
        assertAt(e, src, 2, "b")
    }

    @Test
    fun `a misspelled argument among several not passed is matched to the closest`() {
        val src = "let f = { name: Str, age: Int } -> age\nlet y = f { nmae = \"x\" }"
        val e = rejected(src)
        assertEquals("`f` does not take `nmae` — did you mean `name`?", e.message)
        assertEquals(listOf("`f` takes `name`, `age`"), e.hints)
        assertAt(e, src, 2, "nmae")
    }

    @Test
    fun `a name already passed is not offered for an extra one`() {
        val e = rejected("let add = { x: Int, y: Int } -> x\nlet n = add { x = 1, y = 2, z = 3 }")
        assertEquals("`add` does not take `z`", e.message)
    }

    @Test
    fun `calling a value that is not a function`() {
        val src = "let m = { x: Int } -> x {}"
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`x` is Int, not a function: it cannot be called", e.message)
        assertAt(e, src, 1, "x", nth = 2)
    }

    @Test
    fun `calling the result of a call that is not a function`() {
        val src = "let f = { a: Int } -> a\nlet y = f { a = 1 } { a = 2 }"
        val e = rejected(src)
        assertEquals("the result of `f { … }` is Int, not a function: it cannot be called with another `{ … }`", e.message)
        assertAt(e, src, 2, "f { a = 1 }")
    }

    @Test
    fun `a method read as a field is named as the method`() {
        val src = "let xs = [1, 2]\nlet y = xs.head"
        val e = rejected(src)
        assertEquals(ErrorCode.T0205_FIELD_NOT_FOUND, e.code)
        assertEquals("`head` is a method of `Seq`, not a field: call it `.head {}`", e.message)
        assertAt(e, src, 2, "xs.head")
    }

    @Test
    fun `a field no method is named is not offered as a call`() {
        val e = rejected("let n = \"abc\".len")
        assertEquals(ErrorCode.T0205_FIELD_NOT_FOUND, e.code)
        assertEquals(false, "call it" in e.message, e.message)
    }

    @Test
    fun `an impl operation returning another type than its ability declares`() {
        val src = "ability Sz for 'a where {\n  sz: { it: 'a } -> Int\n}\nimpl Sz for Int where {\n  sz = { it } -> \"s\",\n}"
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`sz` must return Int (ability `Sz` declares it), but this returns Str", e.message)
        assertAt(e, src, 5, "\"s\"")
    }

    @Test
    fun `a call given only some arguments is curried, and said so where its result was meant`() {
        val src = "let f = { a: Int } -> a\nlet y: Int = f {}"
        val e = rejected(src)
        assertEquals("`f {}` is missing `a`, so it is still a function (curried); pass `a` to get the Int", e.hints.first())
        assertAt(e, src, 2, "f {}")
    }

    @Test
    fun `a curried call passed where its result was meant`() {
        val src = "let f = { a: Int } -> a\nlet g = { n: Int } -> n\nlet y = g { n = f {} }"
        val e = rejected(src)
        assertEquals("`n` must be Int, but this is { a: Int } -> Int", e.message)
        assertEquals(true, e.hints.contains("`f {}` is missing `a`, so it is still a function (curried); pass `a` to get the Int"), "${e.hints}")
        assertAt(e, src, 3, "f {}")
    }

    // ---- an operation called through its ability's name is worded as any call's ----

    @Test
    fun `an ability operation called through its ability's name with a misspelled argument names the one it takes`() {
        val src = "let b = Eq.eq { it = 1, x = 2 }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0203_RECORD_EXTRA_FIELDS, e.code)
        assertEquals("`Eq.eq` takes `r`, not `x`", e.message)
        assertEquals(listOf("`Eq.eq` takes `it`, `r`"), e.hints)
        assertAt(e, src, 1, "x")
    }

    @Test
    fun `an ability operation called through its ability's name with an argument of the wrong type is that argument's`() {
        val src = "let b = Eq.eq { it = 1, r = \"s\" }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("`r` must have the same type as `it` (Int), but this is Str", e.message)
        assertEquals(listOf("`Eq.eq` takes `r` and `it` as one type, so a call cannot make them differ"), e.hints)
        assertAt(e, src, 1, "\"s\"")
    }

    @Test
    fun `an ability operation called through its ability's name without the receiver is not offered another name for it`() {
        // `x` is no misspelling of `it`: the receiver is the value the operation works on, and both ways to give it are named.
        val src = "let b = Eq.eq { r = 1, x = 2 }"
        val e = rejected(src)
        assertEquals("`Eq.eq` does not take `x`", e.message)
        assertEquals(
            listOf("`Eq.eq` takes `r`", "pass the value as `it` (`Eq.eq { it = value, r = … }`), or call the operation on it: `value.eq { r = … }`"),
            e.hints,
        )
        assertAt(e, src, 1, "x")
    }

    @Test
    fun `an ability operation called through its ability's name missing an argument names it`() {
        val src = "let a = { it = 1 }\nlet b = Eq.eq { ...a }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0202_RECORD_MISSING_FIELDS, e.code)
        assertEquals("`Eq.eq` needs `r`, which this call does not give", e.message)
        assertAt(e, src, 2, "{ ...a }")
    }

    @Test
    fun `an ability operation called through its ability's name missing the receiver says what the receiver is`() {
        val src = "let a = { r = 1 }\nlet b = Eq.eq { ...a }"
        val e = rejected(src)
        assertEquals(ErrorCode.T0202_RECORD_MISSING_FIELDS, e.code)
        assertEquals("`Eq.eq` needs the value it works on, given as `it`, which this call does not give", e.message)
        assertEquals(listOf("pass the value as `it` (`Eq.eq { it = value, r = … }`), or call the operation on it: `value.eq { r = … }`"), e.hints)
        assertAt(e, src, 2, "{ ...a }")
    }

    @Test
    fun `an ability operation called without its receiver is curried, and the receiver is named where its result was meant`() {
        val src = "let y: Bool = Eq.eq { r = 1 }"
        val e = rejected(src)
        assertEquals(
            "`Eq.eq { … }` is missing `it`, so it is still a function (curried); pass `it` to get the Bool — " +
                "`it` is the value the operation works on; or call it on that value: `value.eq { … }`",
            e.hints.first(),
        )
        assertAt(e, src, 1, "Eq.eq { r = 1 }")
    }

    @Test
    fun `an ability operation given its receiver alone is curried, said so where its result was meant`() {
        val src = "let y: Bool = Eq.eq { it = 1 }"
        val e = rejected(src)
        assertEquals("`Eq.eq { … }` is missing `r`, so it is still a function (curried); pass `r` to get the Bool", e.hints.first())
    }

    @Test
    fun `an effect operation given some of its arguments is curried, said so where its result was meant`() {
        val src = "effect Log where {\n  log: { msg: Str, n: Int } -> Int <Log>\n}\nlet y: Int = Log.log { msg = \"a\" }"
        val e = rejected(src)
        assertEquals("`Log.log { … }` is missing `n`, so it is still a function (curried); pass `n` to get the Int", e.hints.first())
        assertAt(e, src, 4, "Log.log { msg = \"a\" }")
    }

    // ---- a wrong FIRST arm is the one blamed --------------------------------------------------------------

    @Test
    fun `an arm that differs from the function's annotated result is blamed, not the arms after it`() {
        // Was "this arm is Str, but the arms before it are Int" at `"one"` and at `"many"`, then T0210 on the annotation.
        val src = "let f: { n: Int } -> Str = { n } -> match n is\n  0 -> 1\n  1 -> \"one\"\n  _ -> \"many\""
        val e = rejected(src)
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e.code)
        assertEquals("this arm is Int, but `f` is declared to return Str", e.message)
        assertAt(e, src, 2, "1")
    }

    @Test
    fun `a then branch that differs from the let's annotation is blamed, not the else branch`() {
        // Was "the `else` branch is Str, but the `then` branch is Int", then a second error for the annotation.
        val src = "let f = { n: Int } -> do\n  let s: Str = if n > 0 then 1 else \"neg\"\n  s"
        val e = rejected(src)
        assertEquals("the `then` branch is Int, but `s` is declared as Str", e.message)
        assertAt(e, src, 2, "1")
        val g = "let g: { n: Int } -> Str = { n } -> if n > 0 then 1 else \"neg\""
        assertEquals("the `then` branch is Int, but `g` is declared to return Str", rejected(g).message)
    }

    @Test
    fun `an annotation no arm agrees with is still the annotation against the body`() {
        val src = "let f: { n: Int } -> Str = { n } -> match n is\n  0 -> 1\n  _ -> 2"
        val e = rejected(src)
        assertEquals(ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, e.code)
    }

    @Test
    fun `an unannotated first arm against most of the others is the one blamed`() {
        // Was "this arm is Str, but the arms before it are Int" at both `"one"` and `"many"`.
        val src = "let f = { n: Int } -> match n is\n  0 -> 1\n  1 -> \"one\"\n  _ -> \"many\""
        val e = rejected(src)
        assertEquals("arm 1 is Int, but arms 2 and 3 are Str", e.message)
        assertAt(e, src, 2, "1")
    }

    // ---- one fault, many calls ----------------------------------------------------------------------------

    @Test
    fun `a wrong value in a record bound before the calls is reported once, where it is written`() {
        // Was "`order.id` must be Str, but this is Int" three times, once at each call.
        val src = "let describe = { order } -> \"\$(order.id) waiting\"\n" +
            "let main = {} -> do\n" +
            "  let order = { id = 1, status = 0 }\n" +
            "  let a = describe { order }\n" +
            "  let b = describe { order = { ...order, status = 1 } }\n" +
            "  describe { order = { ...order, status = 2 } }"
        val e = rejected(src)
        assertEquals("`order.id` must be Str, but this is Int", e.message)
        assertAt(e, src, 3, "1")
        assertEquals(listOf("`describe` takes `order.id` as Str", "passed to `describe` at lines 4, 5 and 6"), e.hints)
    }

    @Test
    fun `a field a function misreads is reported once, at the read, naming the record`() {
        // Was "`order` has no field `statsu`" three times, once at each call.
        val src = "let describe = { order } -> order.statsu + 1\n" +
            "let main = {} -> do\n" +
            "  let order = { id = 1, status = 0 }\n" +
            "  let a = describe { order }\n" +
            "  let b = describe { order = { ...order, status = 1 } }\n" +
            "  describe { order = { ...order, status = 2 } }"
        val e = rejected(src)
        assertEquals("`order` has no field `statsu`, but it has `status`, spelled nearly so", e.message)
        // The record has the field under the near spelling: the read is what to change (was at the first call's `{ order }`).
        assertAt(e, src, 1, "order.statsu")
        assertEquals(listOf(
            "the record given for `order` has only `id`, `status`",
            "`describe` needs `order` to have `statsu`",
            "one spelling is a typo: write `statsu` in the record, or `status` where `describe` reads the field",
            "passed to `describe` at lines 4, 5 and 6",
        ), e.hints)
        // Where each side came from, as labels: the record where it is written; the read, the error's own span, says what it lacks.
        assertEquals(listOf(
            3 to "the record given for `order` is written here",
            1 to "`order` has no field `statsu`",
        ), e.labels.map { it.loc.startLine to it.message })
    }
}
