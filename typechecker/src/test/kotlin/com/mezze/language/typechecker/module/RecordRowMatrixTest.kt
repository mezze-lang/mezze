package com.mezze.language.typechecker.module

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.langservice.lookup.TypedAstLookup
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
 * Records whose fields a function learns from use, and records whose rows a signature writes, across the module
 * boundary (USER, 2026-12-12): every case below is checked with the functions beside the use, imported, and imported
 * with the store warm, and must come out the same in all three — the type it has, printed, or the error it is.
 *
 *  - a parameter whose fields are learned from use is any record with at least those fields;
 *  - a literal, and a record type a signature writes closed or names, is exactly its fields;
 *  - a spread never adds a field and never changes one's type, and its result is its source's own type;
 *  - a signature written as the inferred type means what leaving it off means.
 */
class RecordRowMatrixTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    /** The functions every case uses, each with the type it is printed with. */
    private val defs = listOf(
        "get_name" to ("{ r } -> r.name" to "{ r: { name: 'a, ... } } -> 'a"),
        "two" to ("{ r } -> r.a + r.b" to "{ r: { a: 'a, b: 'b, ... } } with NumAdd 'b 'a having 'out = 'c -> 'c"),
        "deep" to ("{ r } -> r.a.b" to "{ r: { a: { b: 'a, ... }, ... } } -> 'a"),
        "update_name" to ("{ r, new_name } -> { ...r, name = new_name }" to "{ r: { name: 'a, ...'r }, new_name: 'a } -> { name: 'a, ...'r }"),
        "update_age" to ("{ r, new_age } -> { ...r, age = new_age }" to "{ r: { age: 'a, ...'r }, new_age: 'a } -> { age: 'a, ...'r }"),
        "pass" to ("{ r } -> r" to "{ r: 'a } -> 'a"),
        "wrapped" to ("{ r } -> { inner = { ...r, name = \"w\" } }" to "{ r: { name: Str, ...'r } } -> { inner: { name: Str, ...'r } }"),
        "names" to ("{ rs } -> seq::map { xs = rs, f = { x } -> x.name }" to "{ rs: [{ name: 'a, ... }] } -> ['a]"),
        "some_name" to ("{ o } -> match o is\n  Some { val } -> val.name\n  None -> \"none\"" to "{ o: Option { name: Str, ... } } -> Str"),
        "apply" to ("{ f, r } -> f { r }" to "{ f: { r: 'a } -> 'b, r: 'a } -> 'b"),
        "partial" to ("{ r: { name: Str, ... }, n } -> { ...r, name = n }" to "{ r: { name: Str, ...'r }, n: Str } -> { name: Str, ...'r }"),
        "named" to (": { r: { name: Str, ...'p } } -> { name: Str, ...'p } = { r } -> { ...r, name = \"x\" }" to "{ r: { name: Str, ...'p } } -> { name: Str, ...'p }"),
        "as_inferred" to (": { r: { name: 'a, ...'r }, new_name: 'a } -> { name: 'a, ...'r } = { r, new_name } -> { ...r, name = new_name }" to "{ r: { name: 'a, ...'r }, new_name: 'a } -> { name: 'a, ...'r }"),
        "read_bare" to (": { r: { name: 'a, ... } } -> 'a = { r } -> r.name" to "{ r: { name: 'a, ... } } -> 'a"),
        "narrower" to (": { r: { name: Str } } -> Str = { r } -> r.name" to "{ r: { name: Str } } -> Str"),
        "user_name" to ("{ u: User } -> u.name" to "{ u: User } -> Str"),
        "lit" to ("{ name = \"a\", age = 1 }" to "{ name: Str, age: Int }"),
    )

    private val header = """
        use std::collections::seq
        pub type User = { name: Str, age: Int, id: Int }
    """.trimIndent()

    private val defsSource = header + "\n" + defs.joinToString("\n") { (n, d) ->
        val (body, _) = d
        if (body.startsWith(":")) "pub let $n$body" else "pub let $n = $body"
    }

    private val importLine = "use std::collections::seq\nuse defs::{ User, ${defs.joinToString(", ") { it.first }} }"

    /** A use, and what it is: a printed type, or `error CODE: message` (the message's first line). */
    private val cases = listOf(
        // a field read
        "get_name { r = { name = \"a\" } }" to "Str",
        "get_name { r = { name = \"a\", age = 1 } }" to "Str",
        "get_name { r = { age = 1 } }" to "error T0201: `r` has no field `name`",
        // two fields
        "two { r = { a = 1, b = 2, c = \"x\" } }" to "Int",
        "two { r = { a = 1, b = \"x\" } }" to "error V0402",
        // nested
        "deep { r = { a = { b = 1, z = 2 }, w = 3 } }" to "Int",
        "deep { r = { a = { c = 1 } } }" to "error T0201: `r.a` has no field `b`",
        // a spread update: exact, extra, missing, a type change through the shared variable
        "update_name { r = { name = \"Al\" }, new_name = \"Bo\" }" to "{ name: Str }",
        "update_name { r = { name = \"Al\", age = 3 }, new_name = \"Bo\" }" to "{ name: Str, age: Int }",
        "update_name { r = { age = 3 }, new_name = \"Bo\" }" to "error T0201: `r` has no field `name`",
        "update_name { r = { name = \"Al\" }, new_name = 1 }" to "error T0201: `new_name` must have the same type as `r.name` (Str), but this is Int",
        "update_name { r = { name = 1, tags = [\"x\"] }, new_name = 2 }" to "{ name: Int, tags: [Str] }",
        // chained updates, and composed in an unannotated function of the user
        "update_name { r = update_age { r = { name = \"a\", age = 2, serial = 7 }, new_age = 5 }, new_name = \"b\" }" to "{ name: Str, age: Int, serial: Int }",
        "{ r } -> update_name { r = update_age { r, new_age = 1 }, new_name = \"x\" }" to "{ r: { age: Int, name: Str, ...'r } } -> { name: Str, age: Int, ...'r }",
        "(update_name { r = { name = \"a\", y = 2 }, new_name = \"b\" }).y" to "Int",
        "(update_name { r = { name = \"a\", y = 2 }, new_name = \"b\" }).zzz" to "error T0201",
        "{ p } -> (update_name { r = p, new_name = \"x\" }).extra" to "{ p: { name: Str, extra: 'a, ... } } -> 'a",
        // passed through untouched
        "pass { r = { name = \"a\", age = 1 } }" to "{ name: Str, age: Int }",
        // returned inside another record
        "wrapped { r = { name = \"a\", age = 1 } }" to "{ inner: { name: Str, age: Int } }",
        "(wrapped { r = { name = \"a\", age = 1 } }).inner.age" to "Int",
        // inside a list and an Option
        "names { rs = [{ name = \"a\", age = 1 }, { name = \"b\", age = 2 }] }" to "[Str]",
        "some_name { o = Some { val = { name = \"a\", age = 1 } } }" to "Str",
        // a function value taking the record
        "apply { f = get_name, r = { name = \"a\", age = 1 } }" to "Str",
        // a partially annotated parameter
        "partial { r = { name = \"a\", age = 1 }, n = \"b\" }" to "{ name: Str, age: Int }",
        "partial { r = { name = \"a\" }, n = 1 }" to "error T0201: `n` must be Str, but this is Int",
        // a named written row, an annotation as the inferred type, a bare written row, a narrower annotation
        "named { r = { name = \"a\", age = 1 } }" to "{ name: Str, age: Int }",
        "as_inferred { r = { name = \"a\", age = 1 }, new_name = \"b\" }" to "{ name: Str, age: Int }",
        "{ r } -> as_inferred { r = named { r }, new_name = \"z\" }" to "{ r: { name: Str, ...'r } } -> { name: Str, ...'r }",
        "read_bare { r = { name = 1, more = 2 } }" to "Int",
        "narrower { r = { name = \"a\" } }" to "Str",
        "narrower { r = { name = \"a\", age = 1 } }" to "error T0201: `r` has a field `age` that `narrower` does not take",
        // the closed side stays closed: a let-bound literal into a closed parameter, a named type, a literal
        "do\n  let v = { name = \"a\", age = 1 }\n  narrower { r = v }" to "error T0201: `r` has a field `age` that `narrower` does not take",
        "user_name { u = { name = \"a\", age = 1, id = 2 } }" to "Str",
        "user_name { u = { name = \"a\" } }" to "error T0201: `u` has no field `age`",
        "lit" to "{ name: Str, age: Int }",
        // a spread adds no field and changes no field's type
        "{ ...update_name { r = { name = \"a\", age = 1 }, new_name = \"b\" }, extra = 1 }" to "error T0203",
        "{ ...update_name { r = { name = \"a\", age = 1 }, new_name = \"b\" }, age = \"x\" }" to "error T0201",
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
    fun `each function prints its type, in check output, hover and an importer`(): List<DynamicTest> = defs.flatMap { (name, d) ->
        val expected = d.second
        listOf(
            DynamicTest.dynamicTest("[decl] $name") {
                val r = check(defsSource, "defs_here.mz") as TypeChecker.TypeCheckResult.Success
                assertEquals(expected, prettyPrintType(r.typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == name }.scheme.type))
            },
            DynamicTest.dynamicTest("[hover] $name") {
                val r = check(defsSource, "defs_here.mz") as TypeChecker.TypeCheckResult.Success
                val line = defsSource.lines().indexOfFirst { it.startsWith("pub let $name ") || it.startsWith("pub let $name:") }
                val hit = TypedAstLookup.findAtPosition(r.typedModule!!, line + 1, "pub let ".length + 1)
                val shown = when (hit) {
                    is TypedAstLookup.LookupResult.Binding -> prettyPrintType(hit.type)
                    is TypedAstLookup.LookupResult.Expr -> prettyPrintType(hit.expr.type)
                    else -> error("nothing at $name: $hit")
                }
                assertEquals(expected, shown)
            },
            DynamicTest.dynamicTest("[imported] $name") {
                val r = check(importLine + "\nlet x = 1", "app.mz") as TypeChecker.TypeCheckResult.Success
                val module = r.loadedModules.values.single { it.modulePath.endsWith("defs") }
                assertEquals(expected, prettyPrintType(module.typeContext.getValue(name)))
            },
        )
    }
}
