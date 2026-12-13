package com.mezze.language.typechecker.module

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A local function whose own signature writes a record row its caller supplies (`let f = { r: { x: Int, ... } } -> r.x`) is
 * the same helper as at the top level: each use has a row of its own, so it takes a closed literal with more fields, an open
 * value, and either of two caller rows — and a helper asking one row of two parameters refuses `a` and `b` of two rows, as the
 * top-level helper does.
 *
 * Before: the local function's rows were the signature's own rigid rows at every use, and every call of it with a record was
 * refused (T0201 "This record goes where `{ x, ... }` is asked, whose other fields are the ones the caller passed").
 *
 * Every case is checked with the helper at the top level and inside the body: both must come out as expected.
 */
class LocalRowsParityMatrixTest {

    @TempDir
    lateinit var project: Path

    private val header = """
        use std::int
        pub let k: {} -> { x: Int, ... } = {} -> { x = 1, y = 2 }
    """.trimIndent()

    private val ab = "{ a: { x: Int, ...'a }, b: { x: Int, ...'b } }"
    private val bare = "{ a: { x: Int, ... }, b: { x: Int, ... } }"
    private val differ = "error T0201: `a` and `b` may hold different fields"

    private val helpers = mapOf(
        "bare" to " = { r: { x: Int, ... } } -> r.x",
        "named" to " = { r: { x: Int, ...'r } } -> r",
        "full" to ": { r: { x: Int, ...'r } } -> { x: Int, ...'r } = { r } -> { ...r, x = r.x + 1 }",
        "hidden" to ": { r: { x: Int, ... } } -> { x: Int, ... } = { r } -> r",
        "eq" to ": { r: { x: Int, ...'q }, s: { x: Int, ...'q } } with Eq { x: Int, ...'q } -> Bool = { r, s } -> r == s",
        "one" to " = { r: { x: Int, ...'q }, s: { x: Int, ...'q } } -> r.x + s.x",
    )

    /** A helper, the signature of the function that calls it (null: a value), the call, and what `x` is. */
    private val cases = listOf(
        // closed literals, with more fields than the helper lists
        Triple("bare", null, "h { r = { x = 1, y = 2 } }") to "Int",
        Triple("bare", null, "h { r = { x = 1 } } + h { r = { x = 2, s = \"s\" } }") to "Int",
        Triple("named", null, "(h { r = { x = 1, y = 2 } }).y") to "Int",
        Triple("named", null, "(h { r = { x = 1, y = \"s\" } }).y") to "Str",
        Triple("full", null, "(h { r = { x = 1, y = 2 } }).y") to "Int",
        Triple("hidden", null, "(h { r = { x = 1, y = 2 } }).x") to "Int",
        Triple("hidden", null, "(h { r = { x = 1, y = 2 } }).y") to "error T0201",
        Triple("eq", null, "h { r = { x = 1, y = 2 }, s = { x = 1, y = 3 } }") to "Bool",
        Triple("one", null, "h { r = { x = 1, y = 2 }, s = { x = 1, y = 3 } }") to "Int",
        // an open value, its other fields hidden
        Triple("bare", null, "h { r = k {} }") to "Int",
        Triple("named", null, "(h { r = k {} }).x") to "Int",
        Triple("full", null, "(h { r = k {} }).x") to "Int",
        // caller rows: each use takes its own
        Triple("bare", ": $ab -> Int", "h { r = a } + h { r = b }") to "$ab -> Int",
        Triple("bare", ": $bare -> Int", "h { r = a } + h { r = b }") to "$bare -> Int",
        Triple("named", ": $ab -> { x: Int, ...'b }", "h { r = b }") to "$ab -> { x: Int, ...'b }",
        Triple("full", ": $ab -> { x: Int, ...'a }", "h { r = a }") to "$ab -> { x: Int, ...'a }",
        Triple("named", ": $ab -> { x: Int, ...'b }", "h { r = a }") to "error T0210: `a` and `b` may hold different fields",
        Triple("eq", ": $ab with Eq { x: Int, ...'a } -> Bool", "h { r = a, s = a }") to "$ab with Eq { x: Int, ...'a } -> Bool",
        Triple("one", ": $ab -> Int", "h { r = a, s = a } + h { r = b, s = b }") to "$ab -> Int",
        // one row asked of two caller rows: refused, as at the top level
        Triple("eq", ": $ab with Eq { x: Int, ...'a } -> Bool", "h { r = a, s = b }") to differ,
        Triple("one", ": $ab -> Int", "h { r = a, s = b }") to differ,
        Triple("one", ": $bare -> Int", "h { r = a, s = b }") to differ,
    )

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
    }

    private fun outcome(src: String): String =
        when (val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, "parity.mz"), project, enablePrelude = true)) {
            is TypeChecker.TypeCheckResult.Success ->
                prettyPrintType(r.typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == "x" }.scheme.type)
            is TypeChecker.TypeCheckResult.Failure -> {
                val e = r.errors.singleOrNull() ?: return "errors: ${r.errors.map { it.code.name + " " + it.message }}"
                "error ${e.code.name.substringBefore('_')}: ${e.message.lines().first()}"
            }
        }

    private fun program(helper: String, sig: String?, call: String, local: Boolean): String {
        val def = "let h${helpers.getValue(helper)}"
        val body = if (local) "do\n  $def\n  $call" else call
        val x = if (sig == null) "let x = $body" else "let x$sig = { a, b } -> $body"
        return if (local) "$header\n$x" else "$header\n$def\n$x"
    }

    @TestFactory
    fun `a helper over caller rows is the same inside a body as at the top level`(): List<DynamicTest> = cases.flatMap { (c, expected) ->
        val (helper, sig, call) = c
        listOf(false, true).map { local ->
            DynamicTest.dynamicTest("[${if (local) "local" else "top"}] $helper: ${sig ?: ""} $call") {
                val got = outcome(program(helper, sig, call, local))
                val ok = if (expected.startsWith("error")) got.startsWith(expected) else got == expected
                assert(ok) { "${if (local) "local" else "top"} $helper ${sig ?: ""} $call\n  expected: $expected\n  got:      $got" }
            }
        }
    }
}
