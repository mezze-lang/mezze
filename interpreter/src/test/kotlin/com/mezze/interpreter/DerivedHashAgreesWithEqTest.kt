package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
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
 * `Eq` and `Hash` are one decision, wherever a value sits. `Tens` is a newtype that writes both — two values are equal
 * when they share a ten. A record, an option, a declared type, a sequence or an undeclared constructor holding a `Tens`
 * is compared by `Tens`'s own equality, so it is hashed by `Tens`'s own hash: `a == b` gives equal hashes, and a `Set` or
 * a `Map` finds `b` where `a` was put.
 */
class DerivedHashAgreesWithEqTest {
    private val tens = """
        use std::abilities::compare::{ Eq, Hash }
        use std::collections::set
        use std::collections::map
        use std::collections::seq
        use std::collections::list
        use std::collections::sorted_map
        newtype Tens = Int
        impl Hash for Tens where { hash = {it} -> match it is
          Tens.(a) -> a / 10 }
        impl Eq for Tens where {
          eq = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 == b / 10,
          neq = {it, r} -> it.eq {r = r}.not {}
        }
        type R = { n: Tens, k: Int }
        type V = | P { n: Tens }, Q |
        type Box 'a = { v: 'a }
        type Pair 'k 'v = { a: 'k, b: 'v }
    """.trimIndent()

    private fun run(body: String): String = MezzeTestHelper.run(tens + "\n" + body.trimIndent()).toString()

    /** `a == b`, their hashes agree, and a set holding `a` has `b`. */
    private fun agrees(a: String, b: String, annotation: String = "") = assertEquals(
        "[true, true, true]",
        run("""
            let a$annotation = $a
            let b$annotation = $b
            [a == b, a.hash {} == b.hash {}, set::contains { s = set::from_seq { xs = [a] }, x = b }]
        """),
        "$a against $b",
    )

    @Test
    fun `a record holding a newtype is hashed by the newtype's own hash`() = agrees("{ n = Tens.(11) }", "{ n = Tens.(12) }")

    @Test
    fun `a record inside a record is`() = agrees("{ a = { n = Tens.(11) }, k = 1 }", "{ a = { n = Tens.(12) }, k = 1 }")

    @Test
    fun `an option of a newtype is`() = agrees("Some { val = Tens.(11) }", "Some { val = Tens.(12) }")

    @Test
    fun `a result of a newtype is, on either side`() {
        agrees("Ok { val = Tens.(11) }", "Ok { val = Tens.(12) }", ": Result Tens Str")
        agrees("Err { error = Tens.(11) }", "Err { error = Tens.(12) }", ": Result Str Tens")
    }

    @Test
    fun `a declared record and a declared variant holding a newtype are`() {
        agrees("{ n = Tens.(11), k = 1 }", "{ n = Tens.(12), k = 1 }", ": R")
        agrees("P { n = Tens.(11) }", "P { n = Tens.(12) }", ": V")
    }

    @Test
    fun `a declared type over a parameter is, at a newtype`() {
        agrees("{ v = Tens.(11) }", "{ v = Tens.(12) }", ": Box Tens")
        agrees("{ a = 1, b = Tens.(11) }", "{ a = 1, b = Tens.(12) }", ": Pair Int Tens")
        agrees("{ a = Tens.(11), b = \"x\" }", "{ a = Tens.(12), b = \"x\" }", ": Pair Tens Str")
    }

    @Test
    fun `a sequence, a list, a set and a map of newtypes are`() {
        agrees("[Tens.(11), Tens.(25)]", "[Tens.(12), Tens.(26)]")
        agrees("list::from_seq { xs = [Tens.(11)] }", "list::from_seq { xs = [Tens.(12)] }")
        agrees("set::from_seq { xs = [Tens.(11), Tens.(25)] }", "set::from_seq { xs = [Tens.(26), Tens.(12)] }")
        agrees("map::of { of = [{ k = 1, v = Tens.(11) }] }", "map::of { of = [{ k = 1, v = Tens.(12) }] }")
        assertEquals("[true, true]", run("""
            let a = sorted_map::insert { m = sorted_map::empty {}, k = 1, v = Tens.(11) }
            let b = sorted_map::insert { m = sorted_map::empty {}, k = 1, v = Tens.(12) }
            [a == b, a.hash {} == b.hash {}]
        """))
    }

    @Test
    fun `a container's hash still tells unequal values apart`() = assertEquals(
        "[false, false, false, false, false]",
        run("""
            [[1, 2].hash {} == [2, 1].hash {},
             { n = Tens.(11) }.hash {} == { n = Tens.(21) }.hash {},
             Some { val = Tens.(11) }.hash {} == Some { val = Tens.(21) }.hash {},
             Foo { n = Tens.(11) }.hash {} == Qux { n = Tens.(11) }.hash {},
             map::of { of = [{ k = 1, v = 5 }] }.hash {} == map::of { of = [{ k = 1, v = 6 }] }.hash {}]
        """),
    )

    @Test
    fun `a map keyed by a shape holding a newtype finds an equal key`() = assertEquals(
        "[true, true, true]",
        run("""
            let d = map::insert { m = map::insert { m = map::empty {}, k = { n = Tens.(11), k = 1 }, v = "a" }, k = { n = Tens.(15), k = 1 }, v = "b" }
            let e = map::insert { m = map::empty {}, k = { a = [Tens.(11)], b = Some { val = Tens.(31) } }, v = 7 }
            [map::size { m = d } == 1, map::get { m = d, k = { n = Tens.(19), k = 1 } } == Some { val = "b" },
             map::get { m = e, k = { a = [Tens.(12)], b = Some { val = Tens.(32) } } } == Some { val = 7 }]
        """),
    )

    @Test
    fun `unique keeps one of two equal values`() = assertEquals(
        "[1, 2]",
        run("""
            [seq::size { xs = seq::unique { xs = [{ n = Tens.(11) }, { n = Tens.(12) }] } },
             seq::size { xs = seq::unique { xs = [Some { val = Tens.(11) }, Some { val = Tens.(12) }, None] } }]
        """),
    )

    @Test
    fun `a generic function asking for a hash is handed the shape's own`() = assertEquals(
        "[true, true, true, true, true]",
        run("""
            let h = { x } -> x.hash {}
            let g = { a, b } -> set::contains { s = set::from_seq { xs = [a] }, x = b }
            [h { x = { n = Tens.(11) } } == h { x = { n = Tens.(12) } }, h { x = 1 } == h { x = 1 },
             g { a = { n = Tens.(11) }, b = { n = Tens.(12) } }, g { a = [Tens.(11)], b = [Tens.(12)] }, g { a = 1, b = 1 }]
        """),
    )

    @Test
    fun `constructors no type declares that hold a newtype are compared and hashed by it`() {
        agrees("Foo { n = Tens.(11) }", "Foo { n = Tens.(12) }")
        assertEquals("[false, false, true, true]", run("""
            let pick = { b } -> if b then Foo { n = Tens.(11) } else Bar
            [Foo { n = Tens.(11) } == Qux { n = Tens.(12) }, Foo { n = Tens.(11) } != Foo { n = Tens.(12) },
             [Foo { n = Tens.(11) }, Baz] == [Foo { n = Tens.(12) }, Baz], pick { b = True } == pick { b = True }]
        """))
        assertEquals("[true, true]", run("""
            let f = { x } -> Foo { n = x } == Foo { n = x }
            [f { x = Tens.(1) }, f { x = 2 }]
        """))
    }

    @Test
    fun `a value with no newtype in it hashes as it did`() = assertEquals(
        "[true, true, true]",
        run("""
            [{ a = 1, b = "x" }.hash {} == { a = 1, b = "x" }.hash {}, [1.5].hash {} == [1.5].hash {},
             set::contains { s = set::from_seq { xs = [[1, 2]] }, x = [1, 2] }]
        """),
    )

    @TempDir lateinit var root: Path

    /** The newtype comes from another module, and this one imports neither `Eq` nor `Hash` by name. */
    @Test
    fun `a module that imports only the newtype compares and hashes its shapes by the newtype's own`() {
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("src/tens.mz"), """
            use std::abilities::compare::{ Eq, Hash }
            pub newtype Tens = Int
            impl Hash for Tens where { hash = {it} -> match it is
              Tens.(a) -> a / 10 }
            impl Eq for Tens where {
              eq = {it, r} -> match it is
                Tens.(a) -> match r is
                  Tens.(b) -> a / 10 == b / 10,
              neq = {it, r} -> it.eq {r = r}.not {}
            }
            pub let tens = { n } -> Tens.(n)
        """.trimIndent())
        val main = """
            use tens::{ Tens, tens }
            use std::collections::set
            type R = { n: Tens, k: Int }
            let a: R = { n = tens { n = 11 }, k = 1 }
            let b: R = { n = tens { n = 12 }, k = 1 }
            let c = { n = tens { n = 11 } }
            let d = { n = tens { n = 12 } }
            [a == b, a.hash {} == b.hash {}, set::contains { s = set::from_seq { xs = [a] }, x = b },
             c == d, c.hash {} == d.hash {}, set::contains { s = set::from_seq { xs = [c] }, x = d }]
        """.trimIndent()
        ModuleResolver.clearCache(); TypeChecker.clearCache(); ModuleTypeChecker.clearCache(); ModuleTypeChecker.clearTypeCheckingStack()
        Files.writeString(root.resolve("src/main.mz"), main)
        val checked = TypeChecker().typeCheck(MezzeParser().parseParsedModule(main, root.resolve("src/main.mz").toString()), root.resolve("src"), true, null)
        val engine = Engine.newBuilder().allowExperimentalOptions(true).option("engine.WarnInterpreterOnly", "false").option("engine.Compilation", "false").build()
        val context = Context.newBuilder(MezzeLanguage.ID).engine(engine).allowAllAccess(true).allowExperimentalOptions(true).build()
        try {
            MezzeLanguage.clearLastResult()
            MezzeLanguage.setFunctionsForDirectExecution(checked.loweredFunctions, checked.performerRecords, root)
            context.eval(Source.newBuilder(MezzeLanguage.ID, "", "<test>").buildLiteral())
            assertEquals("[true, true, true, true, true, true]", MezzeLanguage.getLastExecutionResult().toString())
        } finally {
            try { context.close(true) } catch (_: Exception) {}
            try { engine.close() } catch (_: Exception) {}
        }
    }
}
