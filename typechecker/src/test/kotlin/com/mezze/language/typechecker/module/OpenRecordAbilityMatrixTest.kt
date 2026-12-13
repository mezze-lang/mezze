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
 * A parameter whose record a function reads fields of, and asks an ability of, is as a parameter of type `'a` is: the
 * CALLER's record chooses the impl (USER 2026-12-13). `{ r } -> "$(r.name) $(r.label {})"` is
 * `{ r: { name: Str, ...'r } } with Label { name: Str, ...'r } -> Str`:
 *
 *  - no error where it is written, and the constraint always printed — in check output, hover, an importer;
 *  - at a call the impl is chosen for the whole record passed: `{ name, age }` takes `impl Label for Person`; a record
 *    no impl is for is V0402 printed with the fields it really has;
 *  - a caller that is itself general passes the constraint up to its own caller, as with `'a`;
 *  - a record with fields hidden from the user (a result's `...`) chooses no impl: the use is an error saying so, never a
 *    guess at `{ name: Str }`.
 *
 * The definition was refused (T0215 "appears in neither the parameters nor the result"), and with a field read through a
 * `let` it was accepted with `with Label` left unprinted.
 *
 * Every case is checked beside the functions, imported, and imported with the store warm: each must come out the same.
 */
class OpenRecordAbilityMatrixTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    private val header = """
        use std::int
        ability Label for 'a where {
          label : {it: 'a} -> Str
        }
        ability Card for 'a where {
          title : {it: 'a} -> Str,
          rank : {it: 'a} -> Int
        }
        ability Bump for 'a where {
          bump : {it: 'a} -> 'a
        }
        pub type Person = { name: Str, age: Int }
        pub type Owner = { name: Str }
        pub type Pet = { name: Str, owner: Owner }
        impl Label for Int where { label = {it} -> "int" }
        impl Label for Person where { label = {it} -> "person $(it.name)" }
        impl Label for Owner where { label = {it} -> "owner $(it.name)" }
        impl Label for Pet where { label = {it} -> "pet $(it.name)" }
        impl Card for Person where {
          title = {it} -> it.name,
          rank = {it} -> it.age,
        }
        impl Bump for Person where { bump = {it} -> { name = it.name, age = it.age + 1 } }
    """.trimIndent()

    private val r1 = "{ name: Str, ...'r }"

    /** The functions every case uses, each with the type it is printed with. */
    private val defs = listOf(
        // a bare parameter: unchanged
        "bare" to ("{ r } -> r.label {}" to "{ r: 'a } with Label 'a -> Str"),
        // one field, read where its type is settled and where it is not
        "solo" to ("{ r } -> \"$(r.name) $(r.label {})\"" to "{ r: $r1 } with Label $r1 -> Str"),
        "one_let" to ("{ r } -> do\n  let n = r.name\n  r.label {}" to "{ r: { name: 'a, ...'r } } with Label { name: 'a, ...'r } -> Str"),
        "label_first" to ("{ r } -> \"$(r.label {}) $(r.name)\"" to "{ r: $r1 } with Label $r1 -> Str"),
        // two fields, one of them in arithmetic
        "two" to ("{ r } -> do\n  let n: Int = r.age + 1\n  \"$(r.name) $(int::to_str { n = n }) $(r.label {})\"" to
            "{ r: { age: 'a, name: Str, ...'r } } with NumAdd Int 'a having 'out = Int, Label { age: 'a, name: Str, ...'r } -> Str"),
        // nested: the ability of the whole record, and of the record inside it
        "nested" to ("{ r } -> \"$(r.owner.name) $(r.label {})\"" to
            "{ r: { owner: { name: Str, ...'owner }, ...'r } } with Label { owner: { name: Str, ...'owner }, ...'r } -> Str"),
        "inner" to ("{ r } -> \"$(r.owner.name) $(r.owner.label {})\"" to
            "{ r: { owner: { name: Str, ...'owner }, ... } } with Label { name: Str, ...'owner } -> Str"),
        // passed on: the constraint goes up to the caller, as with `'a`
        "passed" to ("{ r } -> solo { r }" to "{ r: $r1 } with Label $r1 -> Str"),
        "passed_read" to ("{ r } -> \"$(r.name)! $(solo { r })\"" to "{ r: $r1 } with Label $r1 -> Str"),
        // an ability of several operations
        "both" to ("{ r } -> \"$(r.name) $(r.title {}) $(int::to_str { n = r.rank {} })\"" to "{ r: $r1 } with Card $r1 -> Str"),
        // an operation that gives the type back
        "bumped" to ("{ r } -> do\n  let n: Str = r.name\n  r.bump {}" to "{ r: $r1 } with Bump $r1 -> $r1"),
        // a parameter written open, bare or with its row named, as the inferred ones (USER 2026-12-13): the fields the
        // function cannot see are its caller's record's, and that record chooses the impl
        "w_bare" to ("{ r: { name: Str, ... } } -> r.label {}" to "{ r: $r1 } with Label $r1 -> Str"),
        "w_read" to ("{ r: { name: Str, ... } } -> \"$(r.name) $(r.label {})\"" to "{ r: $r1 } with Label $r1 -> Str"),
        "w_named" to ("{ r: { name: Str, ...'r } } -> r.label {}" to "{ r: $r1 } with Label $r1 -> Str"),
        "w_passed" to ("{ r: { name: Str, ... } } -> solo { r }" to "{ r: $r1 } with Label $r1 -> Str"),
        "w_both" to ("{ r: { name: Str, ... } } -> \"$(r.title {}) $(int::to_str { n = r.rank {} })\"" to "{ r: $r1 } with Card $r1 -> Str"),
        "w_bumped" to ("{ r: { name: Str, ...'r } } -> r.bump {}" to "{ r: $r1 } with Bump $r1 -> $r1"),
        "w_mixed" to ("{ r: { name: Str, ... }, n: 'a } -> \"$(r.label {}) $(n.label {})\"" to "{ r: $r1, n: 'a } with Label $r1, Label 'a -> Str"),
        // the whole signature written, with the constraint
        "w_full" to (": { r: $r1 } with Label $r1 -> Str = { r } -> r.label {}" to "{ r: $r1 } with Label $r1 -> Str"),
        "w_full_passed" to (": { r: $r1 } with Label $r1 -> Str = { r } -> solo { r }" to "{ r: $r1 } with Label $r1 -> Str"),
        // a record whose fields are hidden from its user
        "k1" to (": {} -> { name: Str, ... } = {} -> { name = \"x\", age = 1 }" to "{} -> { name: Str, ... }"),
    )

    private val defsSource = header + "\n" + defs.joinToString("\n") { (n, d) ->
        val (body, _) = d
        if (body.startsWith(":")) "pub let $n$body" else "pub let $n = $body"
    }

    private val importLine = "use std::int\nuse defs::{ Label, Card, Bump, Person, Owner, Pet, ${defs.joinToString(", ") { it.first }} }"

    private val person = "{ name = \"a\", age = 1 }"
    private val zip = "{ name = \"a\", zip = 1 }"
    private val pet = "{ name = \"p\", owner = { name = \"o\" } }"

    private fun noImpl(shown: String, ability: String = "Label") = "error V0402: $shown does not implement '$ability'"

    private val hiddenLabel = "error V0402: 'Label' is needed at `{ name: Str, ... }`, a record whose other fields are hidden from here"

    /**
     * A use, and what it is: a printed type, or `error CODE: message` (the message's start). A use written `: T = e` is
     * `let x: T = e`; one written `let …` is a declaration of its own, and the case is that `x = 0` checks beside it.
     */
    private val cases = listOf(
        // a bare parameter, unchanged
        "bare { r = 1 }" to "Str",
        "bare { r = \"s\" }" to noImpl("Str"),
        // a closed record type written on the parameter: the call's record is that record, and the call asks for its impl
        "let c = { r: { title: Str } } -> r.label {}\nlet x = c { r = { title = \"a\" } }" to noImpl("{ title: Str }"),
        "let c = { r: { name: Str } } -> r.label {}\nlet x = c { r = { name = \"a\" } }" to "Str",
        // a closed record with an impl: chosen for the whole record
        "solo { r = $person }" to "Str",
        "one_let { r = $person }" to "Str",
        "label_first { r = $person }" to "Str",
        "two { r = $person }" to "Str",
        "nested { r = $pet }" to "Str",
        "inner { r = $pet }" to "Str",
        "passed { r = $person }" to "Str",
        "passed_read { r = $person }" to "Str",
        "both { r = $person }" to "Str",
        "bumped { r = $person }" to "Person",
        "(bumped { r = $person }).age" to "Int",
        // a closed record no impl is for: V0402 with the fields it has (those the function reads first)
        "solo { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "one_let { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "label_first { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "two { r = { name = \"a\", age = 1, zip = 2 } }" to noImpl("{ age: Int, name: Str, zip: Int }"),
        "nested { r = { name = \"p\", owner = { name = \"o\" }, legs = 4 } }" to noImpl("{ owner: { name: Str }, name: Str, legs: Int }"),
        "inner { r = { name = \"p\", owner = { name = \"o\", zip = 3 } } }" to noImpl("{ name: Str, zip: Int }"),
        "inner { r = { name = \"p\", owner = $person } }" to "Str",
        "passed { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "passed_read { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "both { r = $zip }" to noImpl("{ name: Str, zip: Int }", "Card"),
        "bumped { r = $zip }" to noImpl("{ name: Str, zip: Int }", "Bump"),
        // a caller that is itself general passes it up, and its caller's record chooses
        "let g = { r } -> solo { r }\nlet x = g { r = $person }" to "Str",
        "let g = { r } -> solo { r }\nlet x = g { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "let g = { r } -> do\n  let a: Int = r.age\n  solo { r }\nlet x = g { r = $person }" to "Str",
        "let g = { r } -> bumped { r }\nlet x = (g { r = $person }).age" to "Int",
        "let g = { r } -> both { r }\nlet x = g { r = $zip }" to noImpl("{ name: Str, zip: Int }", "Card"),
        // a parameter written open: the caller's whole record chooses, as for the inferred ones
        "w_bare { r = $person }" to "Str",
        "w_bare { r = { name = \"b\" } }" to "Str",
        "w_read { r = $person }" to "Str",
        "w_named { r = $person }" to "Str",
        "w_passed { r = $person }" to "Str",
        "w_both { r = $person }" to "Str",
        "w_bumped { r = $person }" to "Person",
        "(w_bumped { r = $person }).age" to "Int",
        "w_mixed { r = $person, n = 1 }" to "Str",
        "w_full { r = $person }" to "Str",
        "w_full_passed { r = $person }" to "Str",
        "w_bare { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "w_read { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "w_named { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "w_passed { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "w_both { r = $zip }" to noImpl("{ name: Str, zip: Int }", "Card"),
        "w_bumped { r = $zip }" to noImpl("{ name: Str, zip: Int }", "Bump"),
        "w_mixed { r = $person, n = \"s\" }" to noImpl("Str"),
        "w_full { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "let g = { r } -> w_bare { r }\nlet x = g { r = $person }" to "Str",
        "let g = { r } -> w_bare { r }\nlet x = g { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "let g = { r: { name: Str, ... } } -> w_named { r }\nlet x = g { r = $person }" to "Str",
        "let g = { r: { name: Str, ... } } -> w_named { r }\nlet x = g { r = $zip }" to noImpl("{ name: Str, zip: Int }"),
        "w_bare { r = k1 {} }" to hiddenLabel,
        "w_full { r = k1 {} }" to hiddenLabel,
        // a written parameter still lets the function read only the fields it lists
        "let c = { r: { name: Str, ... } } -> r.age" to "error T0303",
        // the whole signature written: as with `'a`, what the body needs of the caller's record the signature must ask for
        ": { r: { name: Str, ...'r } } -> Str = { r } -> r.label {}" to "error T0210",
        ": { r: { name: Str, ... } } -> Str = { r } -> r.label {}" to "error T0210",
        ": { r: { name: Str, ...'r } } -> Str = { r } -> solo { r }" to "error T0210",
        ": { r: 'a } -> Str = { r } -> r.label {}" to "error T0210",
        ": { r: $r1 } with Label $r1 -> Str = { r } -> \"$(r.name) $(solo { r })\"" to "{ r: $r1 } with Label $r1 -> Str",
        // a record with fields hidden from here chooses no impl: never `{ name: Str }`
        "(k1 {}).label {}" to hiddenLabel,
        "solo { r = k1 {} }" to hiddenLabel,
        "one_let { r = k1 {} }" to hiddenLabel,
        "passed { r = k1 {} }" to hiddenLabel,
        "let h = {} -> solo { r = k1 {} }" to hiddenLabel,
        "let g = { r } -> solo { r }\nlet x = g { r = k1 {} }" to hiddenLabel,
        // its listed field is still read
        "(k1 {}).name" to "Str",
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
        val body = when {
            use.startsWith(": ") -> "let x$use"
            use.startsWith("let ") -> if (use.lines().any { it.startsWith("let x ") }) use else "$use\nlet x = 0"
            else -> "let x = $use"
        }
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

    private fun matches(expected: String, got: String) = if (expected.startsWith("error ")) got.startsWith(expected) else got == expected

    @TestFactory
    fun `each use is the same beside the functions, imported, and warm`(): List<DynamicTest> = cases.flatMap { (use, expected) ->
        listOf("same", "imported", "warm").map { mode ->
            DynamicTest.dynamicTest("[$mode] ${use.replace("\n", " ; ")}") {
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
                val r = check(defsSource, "defs_here.mz")
                assert(r is TypeChecker.TypeCheckResult.Success) { "defs: ${(r as TypeChecker.TypeCheckResult.Failure).errors.map { it.code.name + " " + it.message }}" }
                r as TypeChecker.TypeCheckResult.Success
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
