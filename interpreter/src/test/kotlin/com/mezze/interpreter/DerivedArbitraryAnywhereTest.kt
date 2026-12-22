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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * `Arbitrary` derives for a record or variant wherever it is needed: a record is a
 * record and a variant is a variant, declared or anonymous, local or imported.
 *
 * It used to exist only when the module DECLARING the type could name `Arbitrary`,
 * so every type from the stdlib (`FsError`, `HttpError` — the stdlib has no prelude)
 * or from an imported project module type-checked as derivable and then had no impl:
 * V0408 "nothing here determines that type" when compiled. The sampler hid part of
 * it by building anonymous records and `Option`/`Result` itself.
 */
class DerivedArbitraryAnywhereTest {

    @TempDir lateinit var root: Path

    private fun write(module: String, body: String) {
        val file = root.resolve("src").resolve("$module.mz")
        Files.createDirectories(file.parent)
        Files.writeString(file, body.trimIndent())
    }

    private fun check(main: String): TypeCheckResult {
        // The native declarations must be visible to the LOWERING, which runs here, before this test touches the
        // interpreter: with neither NativeBootstrap's hook nor the baked table on this classpath, NativeSignatures
        // is empty and `sample::choose` lowers `__native_seeded_random_int` on the record ABI — which a DSL-declared
        // native has no handler for ("BDSL rejected IR … no-handler"). Run alone, this class failed; in the full
        // suite an earlier test had already loaded MezzeLanguage.
        com.mezze.interpreter.nodes.builtin.dsl.NativeBootstrap.install()
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
        write("main", main)
        val parsed = MezzeParser().parseParsedModule(main.trimIndent(), root.resolve("src/main.mz").toString())
        return TypeChecker().typeCheck(parsed, root.resolve("src"), true, null)
    }

    private fun run(main: String): Any? {
        val checked = check(main)
        val engine = Engine.newBuilder()
            .allowExperimentalOptions(true)
            .option("engine.WarnInterpreterOnly", "false")
            .option("engine.Compilation", "false")
            .build()
        val context = Context.newBuilder(MezzeLanguage.ID)
            .engine(engine).allowAllAccess(true).allowExperimentalOptions(true).build()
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

    /** Draw 20 values of [type] under a seed and say how many came out (proves every one ran). */
    private fun drawn(type: String, extraUse: String = "") = run("""
        use std::abilities::arbitrary::{ Arbitrary }
        use std::effects::sample::{ SeededSample }
        use std::collections::seq
        $extraUse
        let one = {} -> do
          let x: $type = Arbitrary.arbitrary {}
          x
        let main = {} -> perform SeededSample { seed = 7 } in
          seq::size { xs = seq::map { xs = seq::range { start = 0, end = 20 }, f = { x } -> one {} } }
        main {}
    """)

    @Test fun `a variant declared in another project module`() {
        write("shapes", """
            pub type Shape = | Circle { r: Int }, Rect { w: Int, h: Int }, Dot |
        """)
        assertEquals(20L, drawn("Shape", "use shapes::{ Shape }"))
    }

    @Test fun `a record declared in another project module`() {
        write("orders", """
            pub type Order = { item: Str, qty: Int }
        """)
        assertEquals(20L, drawn("Order", "use orders::{ Order }"))
    }

    @Test fun `a stdlib variant - FsError`() =
        assertEquals(20L, drawn("FsError", "use std::effects::filesystem::{ FsError }"))

    @Test fun `a stdlib variant - HttpError`() =
        assertEquals(20L, drawn("HttpError", "use std::effects::http::{ HttpError }"))

    @Test fun `an anonymous record`() = assertEquals(20L, drawn("{ age: Int, name: Str }"))

    @Test fun `an Option and a Result`() {
        assertEquals(20L, drawn("Option Int"))
        assertEquals(20L, drawn("Result Int Str"))
    }

    @Test fun `a record from another module holding a type main never imports`() {
        write("inner", """
            pub type Inner = | Small { n: Int }, Large |
        """)
        write("outer", """
            use inner::{ Inner }
            pub type Outer = { inner: Inner, tag: Str }
        """)
        assertEquals(20L, drawn("Outer", "use outer::{ Outer }"))
    }

    @Test fun `a generic type from another module over a type from another module`() {
        write("shapes", """
            pub type Shape = | Circle { r: Int }, Dot |
            pub type Pair 'a = { l: 'a, r: 'a }
        """)
        assertEquals(20L, drawn("Pair Shape", "use shapes::{ Shape, Pair }"))
        assertEquals(20L, drawn("Pair { n: Int }", "use shapes::{ Pair }"))
        assertEquals(20L, drawn("Option (Pair Shape)", "use shapes::{ Shape, Pair }"))
    }

    /** Each parameter's instance is its own: the anonymous record in the second place is not drawn by the first's. */
    @Test fun `a two-parameter type from another module over an anonymous record`() {
        write("either", """
            pub type Either 'a 'b = | Left { l: 'a }, Right { r: 'b } |
        """)
        val rights = run("""
            use std::abilities::arbitrary::{ Arbitrary }
            use std::effects::sample::{ SeededSample }
            use std::collections::seq
            use either::{ Either }
            use std::str
            let one = {} -> do
              let x: Either Int { z: Str } = Arbitrary.arbitrary {}
              match x is
                Left { l } -> l * 0
                Right { r } -> str::size { s = r.z } * 0 + 1
            let main = {} -> perform SeededSample { seed = 5 } in
              seq::fold { xs = seq::range { start = 0, end = 40 }, init = 0, f = { acc, x } -> acc + one {} }
            main {}
        """) as Long
        assertTrue(rights in 1L..39L, "40 draws of Either Int { z: Str } must reach both constructors, got $rights Rights")
    }

    @Test fun `a type holding a function still does not derive`() {
        write("cbs", """
            pub type Cb = { f: {} -> Int }
        """)
        val e = runCatching { drawn("Cb", "use cbs::{ Cb }") }.exceptionOrNull()
        assertTrue(e != null, "a record holding a function must not derive Arbitrary")
        assertTrue("Arbitrary" in (e!!.message ?: ""), "refused for another reason: ${e.message}")
    }

    @Test fun `an imported type nested in a list and an Option`() {
        write("shapes", """
            pub type Shape = | Circle { r: Int }, Dot |
        """)
        assertEquals(20L, drawn("[Option Shape]", "use shapes::{ Shape }"))
    }

    @Test fun `the drawn values come from the type - every constructor appears`() {
        write("shapes", """
            pub type Shape = | Circle { r: Int }, Rect { w: Int, h: Int }, Dot |
        """)
        val tags = run("""
            use std::abilities::arbitrary::{ Arbitrary }
            use std::effects::sample::{ SeededSample }
            use std::collections::seq
            use shapes::{ Shape }
            let tag = { s: Shape } -> match s is
              Circle { ... } -> "c"
              Rect { ... } -> "r"
              Dot -> "d"
            let one = {} -> do
              let x: Shape = Arbitrary.arbitrary {}
              tag { s = x }
            let main = {} -> perform SeededSample { seed = 3 } in do
              let all = seq::map { xs = seq::range { start = 0, end = 60 }, f = { x } -> one {} }
              seq::size { xs = seq::distinct { xs = all } }
            main {}
        """)
        assertEquals(3L, tags, "60 draws of a 3-constructor imported variant must reach all three")
    }
}
