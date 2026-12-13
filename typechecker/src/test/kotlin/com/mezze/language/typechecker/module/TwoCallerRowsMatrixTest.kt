package com.mezze.language.typechecker.module

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Two rows a signature writes where its callers supply the records — `{ a: { x: Int, ...'a }, b: { x: Int, ...'b } }`, or
 * two bare `...` — are two rows each caller chooses for itself: `a` may be `{ x, y }` and `b` `{ x, z }`. A body that makes
 * them one type (`a == b`, `[a, b]`, `a` passed where `b`'s record is asked) is refused, T0201, saying the two may hold
 * different fields; `...'r` written in both is one row and is accepted, as is the unannotated function (it infers one row).
 *
 * Before: `a == b` was accepted under both signatures, and run on `{ x = 1, y = 2 }` and `{ x = 1, z = "s" }` it compared
 * two records of different types.
 *
 * Every case is checked beside the functions, imported, and imported with the store warm: each must come out the same.
 */
class TwoCallerRowsMatrixTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    private val header = """
        use std::int
        ability Same for 'a where {
          same : {it: 'a, r: 'a} -> Bool
        }
        pub type P = { x: Int, y: Int }
        impl Same for P where { same = {it, r} -> it.x == r.x }
    """.trimIndent()

    private val ab = "{ a: { x: Int, ...'a }, b: { x: Int, ...'b } }"
    private val bare = "{ a: { x: Int, ... }, b: { x: Int, ... } }"
    private val rr = "{ a: { x: Int, ...'r }, b: { x: Int, ...'r } }"
    private val xr = "{ x: Int, ...'r }"

    /** The functions the uses call: each accepted, beside the uses or imported. */
    private val defs = listOf(
        "eq_one" to ": $rr with Eq $xr -> Bool = { a, b } -> a == b",
        "eq_inf" to " = { a, b } -> do\n  let n = a.x\n  a == b",
        "pick" to ": $rr -> $xr = { a, b } -> b",
    )

    private val defsSource = header + "\n" + defs.joinToString("\n") { (n, d) -> "pub let $n$d" }

    private val importLine = "use std::int\nuse defs::{ Same, P, ${defs.joinToString(", ") { it.first }} }"

    private val differ = "error T0201: `a` and `b` may hold different fields"

    /** A use, and what it is: `x`'s printed type, or `error CODE: message` (the message's start). */
    private val cases = listOf(
        // `==` over two caller rows: refused, with and without the constraint written, named rows and bare
        ": $ab with Eq { x: Int, ...'a } -> Bool = { a, b } -> a == b" to differ,
        ": $ab with Eq { x: Int, ...'a }, Eq { x: Int, ...'b } -> Bool = { a, b } -> a == b" to differ,
        ": $ab -> Bool = { a, b } -> a == b" to differ,
        ": $ab with Eq { x: Int, ...'a } -> Bool = { a, b } -> a != b" to differ,
        ": $bare -> Bool = { a, b } -> a == b" to differ,
        ": $bare -> Bool = { a, b } -> a != b" to differ,
        // other two-argument ability operations
        ": $ab with Ord { x: Int, ...'a } -> Bool = { a, b } -> a < b" to differ,
        ": $ab with Same { x: Int, ...'a } -> Bool = { a, b } -> a.same { r = b }" to differ,
        ": $bare -> Bool = { a, b } -> a.same { r = b }" to differ,
        // `a` where `b`'s record is asked: a function asking both of one row, or a list of both
        ": $ab -> { x: Int, ...'a } = { a, b } -> pick { a, b }" to differ,
        ": $bare -> Int = { a, b } -> (pick { a, b }).x" to differ,
        ": $ab with Eq { x: Int, ...'a } -> Bool = { a, b } -> eq_one { a, b }" to differ,
        ": $ab -> Bool = { a, b } -> eq_inf { a, b }" to differ,
        // a record handed back under the other's row: the body's type is not the annotation's, as before (T0210)
        ": $ab -> { x: Int, ...'b } = { a, b } -> a" to "error T0210: `a` and `b` may hold different fields",
        // branches, or elements, each going into a record whose row is hidden (a result's `...`): a record with at least `x`, as before
        ": { a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> { x: Int, ... } = { a, b, c } -> if c then a else b" to
            "{ a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> { x: Int, ... }",
        ": { a: { x: Int, ... }, b: { x: Int, ... }, c: Bool } -> { x: Int, ... } = { a, b, c } -> if c then a else b" to
            "{ a: { x: Int, ... }, b: { x: Int, ... }, c: Bool } -> { x: Int, ... }",
        ": { a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> { x: Int, ... } = { a, b, c } -> match c is\n  True -> a\n  False -> b" to
            "{ a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> { x: Int, ... }",
        ": $ab -> [{ x: Int, ... }] = { a, b } -> [a, b]" to "$ab -> [{ x: Int, ... }]",
        // branches, or a list's elements, joined with nothing asked of them: the fields both list and a row of its own, hidden —
        // the two rows are not made one
        ": { a: { x: Int, ... }, b: { x: Int, ... }, c: Bool } -> Int = { a, b, c } -> (if c then a else b).x" to
            "{ a: { x: Int, ... }, b: { x: Int, ... }, c: Bool } -> Int",
        ": { a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> Int = { a, b, c } -> (if c then a else b).x" to
            "{ a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> Int",
        " = { c: Bool, a: { x: Int, ...'a }, b: { x: Int, ...'b } } -> if c then a else b" to
            "{ c: Bool, a: { x: Int, ...'a }, b: { x: Int, ...'b } } -> { x: Int, ... }",
        ": $ab -> Int = { a, b } -> do\n  let l = [a, b]\n  0" to "$ab -> Int",
        ": $bare -> Int = { a, b } -> do\n  let l = [a, b]\n  0" to "$bare -> Int",
        // …and what is hidden chooses no impl: an equality of the joined records is refused
        ": { a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> Bool = { a, b, c } -> (if c then a else b) == a" to "error ",
        // branches each going into one caller's row: the other's branch is refused
        ": { a: { x: Int, ...'a }, b: { x: Int, ...'b }, c: Bool } -> { x: Int, ...'a } = { a, b, c } -> if c then a else b" to differ,
        // each field compared on its own: no record is made one with the other
        ": $ab -> Bool = { a, b } -> a.x == b.x" to "$ab -> Bool",
        // one row written in both: accepted
        ": $rr with Eq $xr -> Bool = { a, b } -> a == b" to "$rr with Eq $xr -> Bool",
        ": $rr with Same $xr -> Bool = { a, b } -> a.same { r = b }" to "$rr with Same $xr -> Bool",
        ": $rr -> Int = { a, b } -> (pick { a, b }).x" to "$rr -> Int",
        ": $rr with Eq $xr -> Bool = { a, b } -> eq_one { a, b }" to "$rr with Eq $xr -> Bool",
        // unannotated: one row inferred for both
        " = { a, b } -> do\n  let n = a.x\n  a == b" to "{ a: { x: 'a, ...'a2 }, b: { x: 'a, ...'a2 } } with Eq { x: 'a, ...'a2 } -> Bool",
        // the parameters written on the function itself, with no annotation on the binding: as the annotation
        " = { a: { x: Int, ...'a }, b: { x: Int, ...'b } } -> a == b" to differ,
        " = { a: { x: Int, ... }, b: { x: Int, ... } } -> a == b" to differ,
        " = { a: { x: Int, ...'r }, b: { x: Int, ...'r } } -> a == b" to "$rr with Eq $xr -> Bool",
        // a helper over open records, used on each: each use its own record, no error
        ": $ab -> Int = { a, b } -> do\n  let f = { r } -> r.x\n  f { r = a } + f { r = b }" to "$ab -> Int",
        // a local helper asking one row of both: refused (it takes no record but of its own row: one use of it is no new row)
        ": $ab -> Bool = { a, b } -> do\n  let h: { r: { x: Int, ...'q }, s: { x: Int, ...'q } } with Eq { x: Int, ...'q } -> Bool = { r, s } -> r == s\n  h { r = a, s = b }" to "error T0201",
        ": $ab -> Int = { a, b } -> (pick { a, b = a }).x + (pick { a = b, b }).x" to "$ab -> Int",
        // a recursive call passing each where it was: the signature asks a record of each row, and it gets one
        ": { a: { x: Int, ...'a }, b: { x: Int, ...'b }, n: Int } -> Int = { a, b, n } -> if n == 0 then a.x else x { a = a, b = b, n = n - 1 }" to
            "{ a: { x: Int, ...'a }, b: { x: Int, ...'b }, n: Int } -> Int",
        // the accepted ones called: on one record type, and refused on two
        " = eq_one { a = { x = 1, y = 2 }, b = { x = 1, y = 3 } }" to "Bool",
        " = eq_inf { a = { x = 1, y = 2 }, b = { x = 1, y = 3 } }" to "Bool",
        " = eq_one { a = { x = 1, y = 2 }, b = { x = 1, z = \"s\" } }" to "error ",
        " = eq_inf { a = { x = 1, y = 2 }, b = { x = 1, z = \"s\" } }" to "error ",
    )

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        ModuleResolver.cacheStore = lazyOf(store)
        project.resolve("defs.mz").writeText(defsSource)
    }

    @AfterEach
    fun tearDown() {
        ModuleResolver.cacheStore = null
        TypeChecker.clearCache()
    }

    private fun check(src: String, file: String): TypeChecker.TypeCheckResult {
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, file), project, enablePrelude = true)
        CheckedModuleCache.flush()
        return r
    }

    /** What [use] is in [mode]: `x`'s printed type, or the program's one error. */
    private fun outcome(use: String, mode: String): String {
        val body = "let x$use"
        val src = if (mode == "same") "$defsSource\n$body" else "$importLine\n$body"
        if (mode == "warm") { check(src, "app.mz"); TypeChecker.clearCache(); ModuleResolver.clearCache() }
        return when (val r = check(src, if (mode == "same") "same.mz" else "app.mz")) {
            is TypeChecker.TypeCheckResult.Success ->
                prettyPrintType(r.typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == "x" }.scheme.type)
            is TypeChecker.TypeCheckResult.Failure -> {
                val e = r.errors.singleOrNull() ?: return "errors: ${r.errors.map { it.code.name + " " + it.message }}"
                "error ${e.code.name.substringBefore('_')}: ${e.message.lines().first()}" +
                    (if (e.hints.isEmpty()) "" else " | hint: " + e.hints.joinToString(" | "))
            }
        }
    }

    private fun matches(expected: String, got: String) = if (expected.startsWith("error")) got.startsWith(expected) else got == expected

    @TestFactory
    fun `each use is the same beside the functions, imported, and warm`(): List<DynamicTest> = cases.flatMap { (use, expected) ->
        listOf("same", "imported", "warm").map { mode ->
            DynamicTest.dynamicTest("[$mode] ${use.replace("\n", " ; ")}") {
                val got = outcome(use, mode)
                assert(matches(expected, got)) { "[$mode] $use\n  expected: $expected\n  got:      $got" }
            }
        }
    }
}
