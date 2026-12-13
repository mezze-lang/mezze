package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckResult
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleTypeChecker
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.Source
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * A function that reads fields of its parameter and asks an ability of it is `{ r: { name: Str, ...'r } } with Label
 * { name: Str, ...'r } -> …`: the caller's whole record chooses the impl (USER 2026-12-13). Run, the impl chosen for the
 * record passed is the one that runs — `Person`'s for `{ name, age }`, `Owner`'s for `{ name }` — through an import, through
 * a caller that is itself general, and in the functions' own module. The definition was refused (T0215).
 */
class OpenRecordAbilityRuntimeTest {

    @TempDir lateinit var root: Path

    private val labels = """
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
        impl Label for Person where { label = {it} -> "person $(it.name)" }
        impl Label for Owner where { label = {it} -> "owner $(it.name)" }
        impl Label for Pet where { label = {it} -> "pet $(it.name)" }
        impl Card for Person where {
          title = {it} -> "card $(it.name)",
          rank = {it} -> it.age * 10,
        }
        impl Bump for Person where { bump = {it} -> { name = it.name, age = it.age + 1 } }
        pub let solo = { r } -> "$(r.name): $(r.label {})"
        pub let one_let = { r } -> do
          let n = r.name
          r.label {}
        pub let inner = { r } -> "$(r.owner.name) / $(r.owner.label {})"
        pub let both = { r } -> "$(r.name) $(r.title {}) $(int::to_str { n = r.rank {} })"
        pub let bumped = { r } -> do
          let n: Str = r.name
          r.bump {}
        pub let passed = { r } -> solo { r }
        pub let w_bare = { r: { name: Str, ... } } -> "$(r.name): $(r.label {})"
        pub let w_named = { r: { name: Str, ...'r } } -> r.label {}
        pub let w_full: { r: { name: Str, ...'r } } with Label { name: Str, ...'r } -> Str = { r } -> r.label {}
        pub let w_passed = { r: { name: Str, ... } } -> solo { r }
        pub let w_both = { r: { name: Str, ... } } -> "$(r.title {}) $(int::to_str { n = r.rank {} })"
        pub let eq_one: { a: { x: Int, ...'r }, b: { x: Int, ...'r } } with Eq { x: Int, ...'r } -> Bool = { a, b } -> a == b
        pub let eq_inf = { a, b } -> do
          let n = a.x
          a == b
        pub let said = { b } -> if b then "same" else "different"
    """

    private fun write(module: String, body: String) {
        val file = root.resolve("src").resolve("$module.mz")
        Files.createDirectories(file.parent)
        Files.writeString(file, body.trimIndent())
    }

    private fun run(main: String): Any? {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
        write("labels", labels)
        write("main", main)
        val parsed = MezzeParser().parseParsedModule(main.trimIndent(), root.resolve("src/main.mz").toString())
        val checked: TypeCheckResult = TypeChecker().typeCheck(parsed, root.resolve("src"), true, null)
        val engine = Engine.newBuilder().allowExperimentalOptions(true)
            .option("engine.WarnInterpreterOnly", "false").option("engine.Compilation", "false").build()
        val context = Context.newBuilder(MezzeLanguage.ID).engine(engine).allowAllAccess(true).allowExperimentalOptions(true).build()
        try {
            MezzeLanguage.clearLastResult()
            MezzeLanguage.setFunctionsForDirectExecution(checked.loweredFunctions, checked.performerRecords, root)
            context.eval(Source.newBuilder(MezzeLanguage.ID, "", "<test>").buildLiteral())
            return MezzeLanguage.getLastExecutionResult()
        } finally {
            try { context.close(true) } catch (_: Exception) {}
            try { engine.close() } catch (_: Exception) {}
        }
    }

    private val d = '$'

    @Test
    fun `the impl chosen for the record passed runs, through an import`() {
        assertEquals("a: person a | b: owner b | person c | o / owner o", run("""
            use labels::{ Label, solo, one_let, inner }
            "$d(solo { r = { name = "a", age = 1 } }) | $d(solo { r = { name = "b" } }) | $d(one_let { r = { name = "c", age = 2 } }) | $d(inner { r = { name = "p", owner = { name = "o" } } })"
        """))
    }

    @Test
    fun `an ability of several operations, and one that gives the record back`() {
        assertEquals("a card a 30 | 4", run("""
            use labels::{ Card, Bump, both, bumped }
            let b = bumped { r = { name = "x", age = 3 } }
            "$d(both { r = { name = "a", age = 3 } }) | $d(b.age.to_str {})"
        """))
    }

    @Test
    fun `a caller that is itself general passes it up, and its caller's record chooses`() {
        assertEquals("a: person a | b: owner b | q: person q", run("""
            use labels::{ Label, solo, passed }
            let g = { r } -> passed { r }
            "$d(g { r = { name = "a", age = 1 } }) | $d(g { r = { name = "b" } }) | $d(passed { r = { name = "q", age = 9 } })"
        """))
    }

    @Test
    fun `the same programs run in the functions' own module`() {
        assertEquals("a: person a | b: owner b | a card a 30 | 4 | o / owner o", run(labels.trimIndent() + "\n" + """
            let g = { r } -> passed { r }
            let main_value = do
                let b = bumped { r = { name = "x", age = 3 } }
                "$d(g { r = { name = "a", age = 1 } }) | $d(solo { r = { name = "b" } }) | $d(both { r = { name = "a", age = 3 } }) | $d(b.age.to_str {}) | $d(inner { r = { name = "p", owner = { name = "o" } } })"
            main_value
        """.trimIndent()))
    }

    @Test
    fun `a parameter written open chooses as an inferred one does, through an import`() {
        assertEquals("a: person a | b: owner b | person c | owner d | person e | owner f | g: person g | h: owner h | card i 20", run("""
            use labels::{ Label, Card, w_bare, w_named, w_full, w_passed, w_both }
            let p = "$d(w_bare { r = { name = "a", age = 1 } }) | $d(w_bare { r = { name = "b" } })"
            let q = "$d(w_named { r = { name = "c", age = 1 } }) | $d(w_named { r = { name = "d" } })"
            let s = "$d(w_full { r = { name = "e", age = 1 } }) | $d(w_full { r = { name = "f" } })"
            let t = "$d(w_passed { r = { name = "g", age = 1 } }) | $d(w_passed { r = { name = "h" } })"
            "$d(p) | $d(q) | $d(s) | $d(t) | $d(w_both { r = { name = "i", age = 2 } })"
        """))
    }

    /**
     * `==` over two records of ONE row (`...'r` in both, or inferred): the caller's record type chooses the Eq, and it compares
     * every field the caller's records have, not only `x`. Two rows (`...'a`, `...'b`) are refused (TwoCallerRowsMatrixTest);
     * before, such a function ran and compared `{ x = 1, y = 2 }` with `{ x = 1, z = "s" }`.
     */
    @Test
    fun `two records of one row compare by all their fields, through an import, a general caller, and in their own module`() {
        val uses = """
            let g = { a, b } -> eq_one { a, b }
            let p = "$d(said { b = eq_one { a = { x = 1, y = 2 }, b = { x = 1, y = 2 } } }) | $d(said { b = eq_one { a = { x = 1, y = 2 }, b = { x = 1, y = 3 } } })"
            let q = "$d(said { b = eq_inf { a = { x = 1, y = "s" }, b = { x = 1, y = "s" } } }) | $d(said { b = eq_inf { a = { x = 1, y = "s" }, b = { x = 1, y = "t" } } })"
            let main_value = "$d(p) | $d(q) | $d(said { b = g { a = { x = 2 }, b = { x = 2 } } }) | $d(said { b = g { a = { x = 2, z = 1 }, b = { x = 3, z = 1 } } })"
            main_value
        """.trimIndent()
        val expected = "same | different | same | different | same | different"
        assertEquals(expected, run("use labels::{ eq_one, eq_inf, said }\n$uses"))
        assertEquals(expected, run(labels.trimIndent() + "\n" + uses))
    }

    /**
     * A local helper whose signature writes a row its caller supplies runs as the same helper at the top level: each use takes
     * its own record — closed literals with more fields, a caller's records of two rows — and a spread keeps the caller's fields.
     * Before, every call of such a local helper with a record was refused (T0201).
     */
    @Test
    fun `a local helper over open records runs as the top-level one does`() {
        val helpers = """
            let get = { r: { x: Int, ... } } -> r.x
            let bump: { r: { x: Int, ...'r } } -> { x: Int, ...'r } = { r } -> { ...r, x = r.x + 1 }
            let same: { r: { x: Int, ...'q }, s: { x: Int, ...'q } } with Eq { x: Int, ...'q } -> Bool = { r, s } -> r == s
        """.trimIndent()
        val body = """
            "$d(int::to_str { n = get { r = a } + get { r = b } }) $d((bump { r = a }).y) $d(int::to_str { n = (bump { r = b }).z + (bump { r = b }).x }) $d(said { b = same { r = { x = 1, y = 1 }, s = { x = 1, y = 1 } } }) $d(said { b = same { r = { x = 1, y = 1 }, s = { x = 1, y = 2 } } })"
        """.trimIndent()
        val sig = ": { a: { x: Int, y: Str, ...'a }, b: { x: Int, z: Int, ...'b } } -> Str"
        val call = "let main_value = f { a = { x = 1, y = \"s\", w = 0 }, b = { x = 10, z = 7 } }\nmain_value"
        val expected = "11 s 18 same different"
        val local = "use std::int\nuse labels::{ said }\nlet f$sig = { a, b } -> do\n" + (helpers + "\n" + body).prependIndent("  ") + "\n$call"
        val top = "use std::int\nuse labels::{ said }\n$helpers\nlet f$sig = { a, b } -> $body\n$call"
        assertEquals(expected, run(top))
        assertEquals(expected, run(local))
    }

    @Test
    fun `a parameter written open chooses as an inferred one does, in its own module and through a general caller`() {
        assertEquals("person a | owner b | c: person c | d: owner d", run(labels.trimIndent() + "\n" + """
            let g = { r } -> w_named { r }
            let main_value = "$d(g { r = { name = "a", age = 1 } }) | $d(g { r = { name = "b" } }) | $d(w_bare { r = { name = "c", age = 2 } }) | $d(w_bare { r = { name = "d" } })"
            main_value
        """.trimIndent()))
    }
}
