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
 * A bare `...` a signature writes where it HANDS a record out — a result, a value's annotation, a field or argument of
 * either — is fields that exist and its user cannot see (USER, 2026-12-13), as a function returning an interface:
 *
 *  - the body may give any record with at least the listed fields: a literal with more, a spread of a parameter's row,
 *    an open value;
 *  - the user sees the listed fields and a row it cannot open: printed `...`, never taken to be empty — a read of another
 *    field is an error, and so is passing it where a closed record is asked; an unannotated function, which takes any
 *    record with the fields it reads, takes it; a spread of it keeps the row hidden;
 *  - two bare `...` in one signature are two rows, and that is no error; `...'r` written twice is one row, and a body
 *    handing a record back under a row the caller supplies must give that row.
 *
 * An open record type's name (`type Named = { name: Str, ... }`) whose row is carried somewhere else in a printed type
 * is written out with the row named, as the record it stands for would be.
 *
 * Every case is checked beside the functions, imported, and imported with the store warm: each must come out the same.
 */
class HiddenRowMatrixTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    /** The functions every case uses, each with the type it is printed with. */
    private val defs = listOf(
        // body shapes behind one hidden result
        "extra" to (": {} -> { name: Str, ... } = {} -> { name = \"x\", age = 1 }" to "{} -> { name: Str, ... }"),
        "exact" to (": {} -> { name: Str, ... } = {} -> { name = \"x\" }" to "{} -> { name: Str, ... }"),
        "spread" to (": { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> { ...r, name = \"x\" }" to "{ r: { name: Str, ... } } -> { name: Str, ... }"),
        "via_let" to (": { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> do\n  let out = { ...r, name = \"x\" }\n  out" to "{ r: { name: Str, ... } } -> { name: Str, ... }"),
        "via_arms" to (": { r: { name: Str, ... }, b: Bool } -> { name: Str, ... } = { r, b } -> if b then { ...r, name = \"x\" } else { name = \"y\", zip = 1 }" to "{ r: { name: Str, ... }, b: Bool } -> { name: Str, ... }"),
        "via_match" to (": { r: { name: Str, ... }, b: Bool } -> { name: Str, ... } = { r, b } -> match b is\n  True -> { name = \"y\", zip = 1 }\n  False -> r" to "{ r: { name: Str, ... }, b: Bool } -> { name: Str, ... }"),
        "keep" to ("{ r } -> { ...r, name = \"k\" }" to "{ r: { name: Str, ...'r } } -> { name: Str, ...'r }"),
        "via_helper" to (": { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> keep { r }" to "{ r: { name: Str, ... } } -> { name: Str, ... }"),
        "through" to (": { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> r" to "{ r: { name: Str, ... } } -> { name: Str, ... }"),
        // positions
        "va" to (": { name: Str, ... } = { name = \"x\", age = 2 }" to "{ name: Str, ... }"),
        "nest" to (": {} -> { p: { name: Str, ... } } = {} -> { p = { name = \"x\", age = 1 } }" to "{} -> { p: { name: Str, ... } }"),
        "opt" to (": {} -> Option { name: Str, ... } = {} -> Some { val = { name = \"x\", age = 1 } }" to "{} -> Option { name: Str, ... }"),
        "lst" to (": {} -> [{ name: Str, ... }] = {} -> [{ name = \"x\", age = 1 }, { name = \"y\", zip = 2 }]" to "{} -> [{ name: Str, ... }]"),
        "got" to (": {} -> | Got { p: { name: Str, ... } }, Nope | = {} -> Got { p = { name = \"x\", age = 1 } }" to "{} -> | Got { p: { name: Str, ... } }, Nope |"),
        // rows a signature names connect; bare ones are each their own
        "named" to (": { r: { name: Str, ...'p } } -> { name: Str, ...'p } = { r } -> { ...r, name = \"x\" }" to "{ r: { name: Str, ...'p } } -> { name: Str, ...'p }"),
        "mix" to (": { a: { name: Str, ...'p }, b: { name: Str, ... } } -> { x: { name: Str, ...'p }, y: { name: Str, ... } } = { a, b } -> { x = { ...a, name = \"1\" }, y = { ...b, name = \"2\" } }" to "{ a: { name: Str, ...'p }, b: { name: Str, ... } } -> { x: { name: Str, ...'p }, y: { name: Str, ... } }"),
        // what the hidden row goes into
        "open_read" to ("{ v } -> v.name" to "{ v: { name: 'a, ... } } -> 'a"),
        "closed_read" to (": { u: { name: Str } } -> Str = { u } -> u.name" to "{ u: { name: Str } } -> Str"),
        // an open record type's name
        "carried" to ("{ r: Named } -> { ...r, name = \"x\" }" to "{ r: { name: Str, ...'r } } -> { name: Str, ...'r }"),
        "hidden" to (": { r: Named } -> Named = { r } -> { ...r, name = \"x\" }" to "{ r: Named } -> Named"),
        "only_read" to (": { r: Named } -> Str = { r } -> r.name" to "{ r: Named } -> Str"),
        "pair" to ("{ r: Named, s } -> [r, s]" to "{ r: { name: Str, ...'r }, s: { name: Str, ...'r } } -> [{ name: Str, ...'r }]"),
        "either" to ("{ c: Bool, r: Named, s: Named } -> if c then r else s" to "{ c: Bool, r: Named, s: Named } -> Named"),
        "either_bare" to ("{ c: Bool, r: { name: Str, ... }, s: { name: Str, ... } } -> if c then r else s" to "{ c: Bool, r: { name: Str, ... }, s: { name: Str, ... } } -> { name: Str, ... }"),
        "or_literal" to ("{ c: Bool, r: { name: Str, ... } } -> if c then r else { name = \"z\" }" to "{ c: Bool, r: { name: Str, ... } } -> { name: Str, ... }"),
        "literal_or" to ("{ c: Bool, r: { name: Str, ... } } -> if c then { name = \"z\", zip = 1 } else r" to "{ c: Bool, r: { name: Str, ... } } -> { name: Str, ... }"),
        "untouched" to ("{ r: Named } -> r" to "{ r: { name: Str, ...'r } } -> { name: Str, ...'r }"),
        "two_named" to (": { r: Named, s: Named } -> Str = { r, s } -> r.name" to "{ r: Named, s: Named } -> Str"),
    )

    private val header = """
        use std::abilities::convert::{ Into }
        pub type Named = { name: Str, ... }
        impl Into Str for Named where {
          into = { it } -> "named $(it.name)"
        }
    """.trimIndent()

    private val defsSource = header + "\n" + defs.joinToString("\n") { (n, d) ->
        val (body, _) = d
        if (body.startsWith(":")) "pub let $n$body" else "pub let $n = $body"
    }

    private val importLine = "use std::abilities::convert::{ Into }\nuse defs::{ Named, ${defs.joinToString(", ") { it.first }} }"

    private val rec = "{ name = \"a\", age = 1 }"

    /** A use, and what it is: a printed type, or `error CODE: message` (the message's first line). A use written `: T = e` is `let x: T = e`. */
    private val cases = listOf(
        // each body shape: the caller sees the listed fields and a hidden row
        "extra {}" to "{ name: Str, ... }",
        "exact {}" to "{ name: Str, ... }",
        "spread { r = $rec }" to "{ name: Str, ... }",
        "via_let { r = $rec }" to "{ name: Str, ... }",
        "via_arms { r = $rec, b = True }" to "{ name: Str, ... }",
        "via_match { r = $rec, b = True }" to "{ name: Str, ... }",
        "via_helper { r = $rec }" to "{ name: Str, ... }",
        "through { r = $rec }" to "{ name: Str, ... }",
        // a listed field is read; a hidden one is not, whatever the body gave
        "(extra {}).name" to "Str",
        "(extra {}).age" to "error T0201",
        "(exact {}).age" to "error T0201",
        "(spread { r = $rec }).age" to "error T0201",
        "(via_let { r = $rec }).age" to "error T0201",
        "(via_arms { r = $rec, b = True }).age" to "error T0201",
        "(via_match { r = $rec, b = True }).age" to "error T0201",
        "(via_helper { r = $rec }).age" to "error T0201",
        "(through { r = $rec }).age" to "error T0201",
        "(through { r = $rec }).name" to "Str",
        // into an unannotated function: it takes any record with the fields it reads
        "open_read { v = extra {} }" to "Str",
        "open_read { v = spread { r = $rec } }" to "Str",
        "keep { r = extra {} }" to "{ name: Str, ... }",
        // into a closed position: the value may have more fields
        "closed_read { u = extra {} }" to "error T0201",
        "closed_read { u = exact {} }" to "error T0201",
        "closed_read { u = spread { r = { name = \"a\" } } }" to "error T0201",
        ": { name: Str } = extra {}" to "error T0210",
        ": {} -> { name: Str } = {} -> extra {}" to "error T0210",
        ": {} -> { name: Str } = {} -> do\n  let v = extra {}\n  v" to "error T0210",
        ": { name: Str, ... } = extra {}" to "{ name: Str, ... }",
        ": {} -> { name: Str, ... } = {} -> extra {}" to "{} -> { name: Str, ... }",
        // a spread of it keeps the row hidden, adds no field and changes no field's type
        "{ ...extra {}, name = \"y\" }" to "{ name: Str, ... }",
        "do\n  let u = extra {}\n  { ...u, name = \"y\" }" to "{ name: Str, ... }",
        "{ ...extra {}, age = 1 }" to "error T0203",
        "{ ...extra {}, name = 1 }" to "error T0201",
        // branches: either a literal or the hidden value, so the hidden row, in either order
        "if True then extra {} else { name = \"z\" }" to "{ name: Str, ... }",
        "if True then { name = \"z\" } else extra {}" to "{ name: Str, ... }",
        "if True then { name = \"z\", age = 2 } else extra {}" to "{ name: Str, ... }",
        "(if True then { name = \"z\", age = 2 } else extra {}).age" to "error T0201",
        "[{ name = \"z\" }, extra {}]" to "[{ name: Str, ... }]",
        "[extra {}, { name = \"z\" }]" to "[{ name: Str, ... }]",
        // positions
        "va" to "{ name: Str, ... }",
        "va.name" to "Str",
        "va.age" to "error T0303",
        "(nest {}).p" to "{ name: Str, ... }",
        "(nest {}).p.age" to "error T0303",
        "opt {}" to "Option { name: Str, ... }",
        "match opt {} is\n  Some { val } -> val.name\n  None -> \"\"" to "Str",
        "match opt {} is\n  Some { val } -> val.age\n  None -> 0" to "error T0303",
        "lst {}" to "[{ name: Str, ... }]",
        "match got {} is\n  Got { p } -> p.name\n  Nope -> \"\"" to "Str",
        "match got {} is\n  Got { p } -> p.age\n  Nope -> 0" to "error T0303",
        // a named row connects: the caller's fields come back
        "named { r = $rec }" to "{ name: Str, age: Int }",
        "(named { r = $rec }).age" to "Int",
        "named { r = extra {} }" to "{ name: Str, ... }",
        "mix { a = $rec, b = $rec }" to "{ x: { name: Str, age: Int }, y: { name: Str, ... } }",
        "(mix { a = $rec, b = $rec }).x.age" to "Int",
        "(mix { a = $rec, b = $rec }).y.age" to "error T0303",
        // a record handed back under a row the caller supplies must be one of that row
        ": { a: { name: Str, ...'r } } -> { name: Str, ...'r } = { a } -> { name = \"x\" }" to "error T0210",
        ": { a: { name: Str, ...'r }, b: { name: Str, ...'s } } -> { name: Str, ...'r } = { a, b } -> { ...b, name = \"x\" }" to "error T0210",
        ": { a: { name: Str, ...'r }, b: { name: Str, ...'s } } -> { name: Str, ...'r } = { a, b } -> do\n  let out = { ...b, name = \"x\" }\n  out" to "error T0210",
        ": { a: { name: Str, ...'r } } -> { name: Str, ...'r } = { a } -> extra {}" to "error T0210",
        ": { a: { name: Str, ...'r }, f: { name: Str, ...'r } -> Int } -> Int = { a, f } -> f { name = \"x\" }" to "error T0201",
        ": { a: { name: Str, ...'r }, f: { name: Str, ...'r } -> Int } -> Int = { a, f } -> f { ...a, name = \"y\" }" to "{ a: { name: Str, ...'r }, f: { name: Str, ...'r } -> Int } -> Int",
        // the same with no annotation on the binding: a typed parameter's row is its caller's too
        "{ a: { name: Str, ...'r }, f: { name: Str, ...'r } -> Int } -> f { name = \"x\" }" to "error T0201",
        "{ a: { name: Str, ...'r }, f: { name: Str, ...'r } -> Int } -> f { ...a, name = \"y\" }" to "{ a: { name: Str, ...'r }, f: { name: Str, ...'r } -> Int } -> Int",
        // a row the caller supplies is not given back closed
        ": { a: { name: Str, ... } } -> { name: Str } = { a } -> a" to "error T0210",
        // an open record type's name: carried, it is written out; written as a result, its row is hidden
        "carried { r = $rec }" to "{ name: Str, age: Int }",
        "(carried { r = $rec }).age" to "Int",
        "hidden { r = $rec }" to "Named",
        "(hidden { r = $rec }).age" to "error T0201",
        "untouched { r = $rec }" to "{ name: Str, age: Int }",
        "only_read { r = $rec }" to "Str",
        // a branch of a parameter and a record beside it: neither's other fields are the other's
        "either { c = True, r = $rec, s = { name = \"b\", zip = 2 } }" to "Named",
        "(either { c = False, r = $rec, s = { name = \"b\", zip = 2 } }).age" to "error T0201",
        "either_bare { c = True, r = $rec, s = { name = \"b\", zip = 2 } }" to "{ name: Str, ... }",
        "(either_bare { c = False, r = $rec, s = { name = \"b\", zip = 2 } }).age" to "error T0201",
        "(or_literal { c = False, r = $rec }).age" to "error T0201",
        "(or_literal { c = False, r = $rec }).name" to "Str",
        "(literal_or { c = True, r = $rec }).zip" to "error T0201",
        "pair { r = $rec, s = { name = \"b\", age = 2 } }" to "[{ name: Str, age: Int }]",
        "(carried { r = $rec }).zzz" to "error T0201: record fields don't match: missing 'zzz'",
        "closed_read { u = carried { r = $rec } }" to "error T0201: `u` has a field `age` that `closed_read` does not take",
        // and in a message
        ": Int = carried { r = $rec }" to "error T0210: Type annotation mismatch for 'x': declared as Int but expression has type { name: Str, age: Int }",
        ": Int = carried" to "error T0210: Type annotation mismatch for 'x': declared as Int but expression has type { r: { name: Str, ...'r } } -> { name: Str, ...'r }",
        ": Int = hidden" to "error T0210: Type annotation mismatch for 'x': declared as Int but expression has type { r: Named } -> Named",
        ": Int = extra {}" to "error T0210: Type annotation mismatch for 'x': declared as Int but expression has type { name: Str, ... }",
        ": Int = hidden { r = $rec }" to "error T0210: Type annotation mismatch for 'x': declared as Int but expression has type Named",
        "{ r } -> carried { r }" to "{ r: { name: Str, ...'r } } -> { name: Str, ...'r }",
        ": Named = { name = \"a\", age = 1 }" to "Named",
        // written out, it is still the name's: the name's impl answers for it
        ": Str = (carried { r = $rec }).into {}" to "Str",
        ": Str = (hidden { r = $rec }).into {}" to "Str",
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
        val body = if (use.startsWith(": ")) "let x$use" else "let x = $use"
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
            DynamicTest.dynamicTest("[warm] $name") {
                check(importLine + "\nlet x = 1", "app.mz")
                TypeChecker.clearCache(); ModuleResolver.clearCache()
                val r = check(importLine + "\nlet x = 1", "app.mz") as TypeChecker.TypeCheckResult.Success
                val module = r.loadedModules.values.single { it.modulePath.endsWith("defs") }
                assertEquals(expected, prettyPrintType(module.typeContext.getValue(name)))
            },
        )
    }
}
