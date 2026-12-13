package com.mezze.language.typechecker.module

import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.compiler.ConstrainedValues
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A top-level value whose ability use nothing in its own definition settles — `result = 42.convert {}` — stays
 * general, `'a with Convert 'a Int`, and EACH use chooses its own type (USER 2026-12-13): beside the value exactly as
 * through an import, and with the store warm. Every case is checked in the three and must come out the same: the type
 * each name has, printed as `mez check` prints it, or the error it is.
 *
 * Beside the value, the first use settled it (`let s: Str = result` made it `Str`), so a second use at another type
 * was refused (T0210 "declared as Float but expression has type Str"), while an importer took both.
 */
class ConstrainedValueMatrixTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    private val head = """
        use std::int
        ability Convert 'b for 'a where {
          convert : {it: 'a} -> 'b
        }
        impl Convert Str for Int where { convert = {it} -> int::to_str {n = it} }
    """.trimIndent()

    /** Three impls, at Str, Float and Int. */
    private val all = head + "\n" + """
        impl Convert Float for Int where { convert = {it} -> 1.5 }
        impl Convert Int for Int where { convert = {it} -> it + 1 }
        pub let result = 42.convert {}
    """.trimIndent()

    /** One impl in scope: it does not choose a use's type — the use does, as at `42.convert {}` itself. */
    private val one = head + "\npub let result = 42.convert {}"

    private var defs = all

    private val general = "'a with Convert 'a Int"

    /** A program using `result`, and what each name it binds is: a printed type, or `error CODE` for the program's one error. */
    private val cases: List<Pair<String, Map<String, String>>> = listOf(
        // uses at one, two and three types, as annotations
        "let s: Str = result" to mapOf("s" to "Str"),
        "let s: Str = result\nlet x: Float = result" to mapOf("s" to "Str", "x" to "Float"),
        "let x: Float = result\nlet s: Str = result" to mapOf("s" to "Str", "x" to "Float"),
        "let s: Str = result\nlet x: Float = result\nlet n: Int = result" to mapOf("s" to "Str", "x" to "Float", "n" to "Int"),
        // the same type more than once, mixed with others
        "let a: Str = result\nlet b: Str = result\nlet c: Float = result\nlet d: Float = result" to
            mapOf("a" to "Str", "b" to "Str", "c" to "Float", "d" to "Float"),
        // an argument of a function whose parameter is typed
        "let take = {v: Float} -> v\nlet a = take {v = result}\nlet b: Str = result" to mapOf("a" to "Float", "b" to "Str"),
        "let takeS = {v: Str} -> v\nlet takeI = {v: Int} -> v\nlet a = takeS {v = result}\nlet b = takeI {v = result}" to mapOf("a" to "Str", "b" to "Int"),
        // the result of an annotated function
        "let g: {} -> Float = {} -> result\nlet h: {} -> Str = {} -> result" to mapOf("g" to "{} -> Float", "h" to "{} -> Str"),
        // record fields
        "let rec: {a: Str, b: Float, c: Int} = {a = result, b = result, c = result}" to mapOf("rec" to "{ a: Str, b: Float, c: Int }"),
        // list elements
        "let l: [Str] = [result, result]\nlet m: [Float] = [result]" to mapOf("l" to "[Str]", "m" to "[Float]"),
        // match arms
        "let k: Float = match 1 is\n  1 -> result\n  _ -> 2.5\nlet j: Str = match 2 is\n  1 -> \"one\"\n  _ -> result" to mapOf("k" to "Float", "j" to "Str"),
        // inside another top-level value: that value is general in its turn, each of its uses choosing
        "let t = result\nlet a: Str = t\nlet b: Float = t" to mapOf("t" to general, "a" to "Str", "b" to "Float"),
        "let t = {v = result}\nlet a: {v: Str} = t\nlet b: {v: Int} = t" to mapOf("t" to "{ v: 'a } with Convert 'a Int", "a" to "{ v: Str }", "b" to "{ v: Int }"),
        // inside a function: the function is general, each call choosing
        "let f = {} -> result\nlet a: Str = f {}\nlet b: Float = f {}" to mapOf("f" to "{} with Convert 'a Int -> 'a", "a" to "Str", "b" to "Float"),
        "let f = {} -> result\nlet a: Str = f {}\nlet b: Float = result" to mapOf("f" to "{} with Convert 'a Int -> 'a", "a" to "Str", "b" to "Float"),
        // nothing using it
        "let other = 1" to mapOf("other" to "Int"),
        // a use at a type no impl is for
        "let b: Bool = result" to mapOf("" to "error V0402"),
        // a use nothing settles: the module's expression is a value of a type nothing chooses
        "result" to mapOf("" to "error T0215"),
        "let t = result\nt" to mapOf("" to "error T0215"),
    )

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        ModuleResolver.cacheStore = lazyOf(store)
        project.resolve("defs.mz").writeText(defs)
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

    /** What each of [names] is when [body] is checked in [mode]: its printed type, or the one error (`""`), and `result`'s own type beside it. */
    private fun outcome(body: String, names: Set<String>, mode: String): Map<String, String> {
        val src = if (mode == "same") "$defs\n$body" else "use defs::{ Convert, result }\n$body"
        val file = if (mode == "same") "same.mz" else "app.mz"
        if (mode == "warm") { check(src, file); TypeChecker.clearCache(); ModuleResolver.clearCache() }
        return when (val r = check(src, file)) {
            is TypeChecker.TypeCheckResult.Success -> {
                val m = r.typedModule!!
                val decls = m.decls.filterIsInstance<TypedLetDecl>()
                val out = names.associateWith { n -> decls.singleOrNull { it.name == n }?.let { ConstrainedValues.shown(it, m) } ?: "<none>" }.toMutableMap()
                if (mode == "same") out["result"] = ConstrainedValues.shown(decls.single { it.name == "result" }, m)
                out
            }
            is TypeChecker.TypeCheckResult.Failure -> {
                val e = r.errors.singleOrNull() ?: return mapOf("" to "errors: ${r.errors.map { it.code.name + " " + it.message }}")
                mapOf("" to "error ${e.code.name.substringBefore('_')}: ${e.message.lines().first()}")
            }
        }
    }

    /**
     * With one impl in scope it still does not choose a use's type, beside the value or through an import: a use nothing
     * settles is one nothing settles (T0215), and a function over the value is general, as over `42.convert {}` itself.
     * Through an import, that impl was taken (`r` alone was `Str`, `{} -> r` was `{} -> Str`).
     */
    private val single: List<Pair<String, Map<String, String>>> = listOf(
        "let s: Str = result" to mapOf("s" to "Str"),
        "let f = {} -> result" to mapOf("f" to "{} with Convert 'a Int -> 'a"),
        "let f = {} -> result\nlet s: Str = f {}" to mapOf("f" to "{} with Convert 'a Int -> 'a", "s" to "Str"),
        "let t = result\nlet s: Str = t" to mapOf("t" to general, "s" to "Str"),
        "result" to mapOf("" to "error T0215"),
        "let t = result\nt" to mapOf("" to "error T0215"),
    )

    @TestFactory
    fun `each use chooses its own type beside the value, imported, and warm`(): List<DynamicTest> = matrix(all, cases)

    @TestFactory
    fun `with one impl in scope, each use still chooses its own type`(): List<DynamicTest> = matrix(one, single)

    private fun matrix(source: String, of: List<Pair<String, Map<String, String>>>): List<DynamicTest> = of.flatMap { (body, expected) ->
        listOf("same", "imported", "warm").map { mode ->
            DynamicTest.dynamicTest("[$mode] ${body.replace("\n", " ; ")}") {
                defs = source
                project.resolve("defs.mz").writeText(defs)
                val got = outcome(body, expected.keys, mode)
                val error = expected[""]
                if (error != null) {
                    assertTrue(got[""]?.startsWith("$error:") == true) { "[$mode] $body\n  expected: $error\n  got:      $got" }
                } else {
                    val want = if (mode == "same") expected + ("result" to general) else expected
                    assertTrue(got == want) { "[$mode] $body\n  expected: $want\n  got:      $got" }
                }
            }
        }
    }
}
