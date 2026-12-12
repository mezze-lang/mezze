package com.mezze.language.typechecker.module

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Calls of functions whose constraints carry associated types (`with NumMul Int 'c having 'out = 'b`), across the
 * module boundary (USER, 2026-12-12): every case is checked with the functions beside the use, imported, and imported
 * with the store warm, and must come out the same in all three — the type it has, printed, or the error it is.
 *
 * An importer dropped the associated types of a constraint whose first argument the scheme fixed (`NumMul Int 'c`),
 * so `sq { r = 2 }` was `Int` beside `sq` and `'a`, with no error, through an import. A use whose constraint nothing
 * can settle is an error wherever it is written, never a bare `'a`.
 */
class AssocTypeMatrixTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    private val abilities = """
        ability Conv 'k for 'a having 'out where {
          conv: { it: 'a, k: 'k } -> 'out
        }

        impl Conv Int for Int having 'out = Str where {
          conv = { it, k } -> "int"
        }

        impl Conv Int for Float having 'out = Bool where {
          conv = { it, k } -> True
        }

        ability Pick for 'a where {
          pick: {} -> 'a
        }

        impl Pick for Int where {
          pick = {} -> 7
        }

        impl Pick for Float where {
          pick = {} -> 7.5
        }
    """.trimIndent()

    /** The functions every case uses, each with the type it is printed with. */
    private val defs = listOf(
        "sq" to ("{ r } -> r * r * 3" to "{ r: 'a } with NumMul 'a 'a having 'out = 'c, NumMul Int 'c having 'out = 'b -> 'b"),
        "fsq" to ("{ r } -> r * r * 3.0" to "{ r: 'a } with NumMul 'a 'a having 'out = 'c, NumMul Float 'c having 'out = 'b -> 'b"),
        "chain" to ("{ a, b } -> a * b + a * 2 - b" to "{ a: 'a, b: 'b } with NumMul 'b 'a having 'out = 'e, NumMul Int 'a having 'out = 'd, NumAdd 'd 'e having 'out = 'f, NumSub 'b 'f having 'out = 'c -> 'c"),
        "conv_of" to ("{ x } -> Conv.conv { it = x, k = 1 }" to "{ x: 'a } with Conv Int 'a having 'out = 'b -> 'b"),
        "via" to ("{ y } -> conv_of { x = y }" to "{ y: 'a } with Conv Int 'a having 'out = 'b -> 'b"),
        "wrap" to ("{ y } -> { a = conv_of { x = 1 }, b = y }" to "{ y: 'a } -> { a: Str, b: 'a }"),
        "inner" to ("{ v } -> v * 2 + 1" to "{ v: 'a } with NumMul Int 'a having 'out = 'c, NumAdd Int 'c having 'out = 'b -> 'b"),
        "outer" to ("{ w } -> inner { v = w } * 3" to "{ w: 'a } with NumMul Int 'a having 'out = 'c, NumAdd Int 'c having 'out = 'd, NumMul Int 'd having 'out = 'b -> 'b"),
        "any" to ("{} -> Pick.pick {}" to "{} with Pick 'a -> 'a"),
    )

    private val defsSource = abilities + "\n\n" + defs.joinToString("\n") { (n, d) -> "pub let $n = ${d.first}" }

    private val importLine = "use defs::{ ${defs.joinToString(", ") { it.first }} }"

    /** A use, and what it is: a printed type, or `error CODE: message` (the message's first line). */
    private val cases = listOf(
        // a built-in operator ability whose constraint the scheme fixes an argument of: `NumMul Int 'c having 'out = 'b`
        "sq { r = 2 }" to "Int",
        "fsq { r = 2.0 }" to "Float",
        "sq { r = sq { r = 2 } }" to "Int",
        "chain { a = 2, b = 3 }" to "Int",
        "{ n } -> sq { r = n } + 1" to "{ n: 'a } with NumMul 'a 'a having 'out = 'c, NumMul Int 'c having 'out = 'd, NumAdd Int 'd having 'out = 'b -> 'b",
        "sq { r = \"s\" }" to "error V0402",
        // a user ability with an associated type
        "conv_of { x = 1 }" to "Str",
        "conv_of { x = 2.0 }" to "Bool",
        "conv_of { x = \"s\" }" to "error V0402",
        // resolved inside another generic function
        "via { y = 2.0 }" to "Bool",
        "wrap { y = True }" to "{ a: Str, b: Bool }",
        "outer { w = 4 }" to "Int",
        // nothing can settle the constraint: an error, not `'a`
        "conv_of { x = any {} }" to "error T0215",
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

    /** What [use] is in [mode]: its printed type, or its one error. */
    private fun outcome(use: String, mode: String): String {
        val body = "let x = $use"
        val src = if (mode == "same") "$defsSource\n$body" else "$importLine\n$body"
        if (mode == "warm") { check(src, "app.mz"); TypeChecker.clearCache(); ModuleResolver.clearCache() }
        return when (val r = check(src, if (mode == "same") "same.mz" else "app.mz")) {
            is TypeChecker.TypeCheckResult.Success ->
                prettyPrintType(r.typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == "x" }.scheme.type)
            is TypeChecker.TypeCheckResult.Failure -> {
                val e = r.errors.singleOrNull() ?: return "errors: ${r.errors.map { it.code.name + " " + it.message }}"
                "error ${e.code.name.substringBefore('_')}: ${e.message.lines().first()}"
            }
        }
    }

    private fun matches(expected: String, got: String) =
        if (expected.startsWith("error ") && ':' !in expected) got.startsWith("$expected:") else got == expected

    @TestFactory
    fun `each use is the same beside the functions, imported, and warm`(): List<DynamicTest> = cases.flatMap { (use, expected) ->
        listOf("same", "imported", "warm").map { mode ->
            DynamicTest.dynamicTest("[$mode] $use") {
                val got = outcome(use, mode)
                assert(matches(expected, got)) { "[$mode] $use\n  expected: $expected\n  got:      $got" }
            }
        }
    }

    @TestFactory
    fun `each function prints its type, in check output and an importer`(): List<DynamicTest> = defs.flatMap { (name, d) ->
        val expected = d.second
        listOf(
            DynamicTest.dynamicTest("[decl] $name") {
                val r = check(defsSource, "defs_here.mz") as TypeChecker.TypeCheckResult.Success
                assertEquals(expected, prettyPrintType(r.typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == name }.scheme.type))
            },
            DynamicTest.dynamicTest("[imported] $name") {
                val r = check(importLine + "\nlet x = 1", "app.mz") as TypeChecker.TypeCheckResult.Success
                val module = r.loadedModules.values.single { it.modulePath.endsWith("defs") }
                assertEquals(expected, prettyPrintType(module.typeContext.getValue(name)))
            },
        )
    }
}
