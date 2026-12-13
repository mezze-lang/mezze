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
 * A bare `...` a signature writes where it hands a record out is fields the user cannot see (USER, 2026-12-13): the body
 * gives any record with at least the listed fields, and a caller — in the module or importing it — runs with the fields
 * it lists, passes the value on to a function that reads them, and spreads it. An open record type's name whose row is
 * carried gives the caller's fields back.
 */
class HiddenRowRuntimeTest {

    @TempDir lateinit var root: Path

    private val people = """
        pub type Named = { name: Str, ... }
        pub let extra: {} -> { name: Str, ... } = {} -> { name = "ex", age = 1 }
        pub let spread: { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> { ...r, name = "sp" }
        pub let via_let: { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> do
            let out = { ...r, name = "vl" }
            out
        pub let arms: { r: { name: Str, ... }, b: Bool } -> { name: Str, ... } = { r, b } -> if b then { ...r, name = "a1" } else { name = "a2", zip = 9 }
        pub let many: {} -> [{ name: Str, ... }] = {} -> [{ name = "m1", age = 1 }, { name = "m2", zip = 2 }]
        pub let nest: {} -> { p: { name: Str, ... } } = {} -> { p = { name = "ne", age = 1 } }
        pub let mix: { a: { name: Str, ...'p }, b: { name: Str, ... } } -> { x: { name: Str, ...'p }, y: { name: Str, ... } } = { a, b } -> { x = { ...a, name = "x" }, y = { ...b, name = "y" } }
        pub let read = { v } -> v.name
        pub let carried = { r: Named } -> { ...r, name = "ca" }
        pub let hidden: { r: Named } -> Named = { r } -> { ...r, name = "hi" }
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
        write("people", people)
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
    fun `each body shape behind a hidden result runs through an import, its listed field read`() {
        assertEquals("ex sp vl a1 a2 m1 m2 ne", run("""
            use std::collections::seq
            use people::{ extra, spread, via_let, arms, many, nest }
            let r = { name = "in", age = 3 }
            let names = seq::map { xs = many {}, f = { x } -> x.name }
            "$d((extra {}).name) $d((spread { r }).name) $d((via_let { r }).name) $d((arms { r, b = True }).name) $d((arms { r, b = False }).name) $d(seq::join { xs = names, sep = " " }) $d((nest {}).p.name)"
        """))
    }

    @Test
    fun `a hidden result goes to a function that reads its listed fields, and spreads keeping them`() {
        assertEquals("ex ex2 sp", run("""
            use people::{ extra, spread, read }
            let e = extra {}
            let moved = { ...e, name = "ex2" }
            "$d(read { v = e }) $d(moved.name) $d(read { v = spread { r = { name = "a", age = 1 } } })"
        """))
    }

    @Test
    fun `a hidden result beside a literal, in a branch and a list`() {
        assertEquals("lit ex z", run("""
            use std::collections::seq
            use people::{ extra }
            let a = if True then { name = "lit" } else extra {}
            let b = [extra {}, { name = "z" }]
            "$d(a.name) $d(seq::join { xs = seq::map { xs = b, f = { x } -> x.name }, sep = " " })"
        """))
    }

    @Test
    fun `a named row gives the caller's fields back, a bare one beside it hides them`() {
        assertEquals("x 7 y", run("""
            use people::{ mix }
            let m = mix { a = { name = "a", n = 7 }, b = { name = "b", n = 8 } }
            "$d(m.x.name) $d(m.x.n.to_str {}) $d(m.y.name)"
        """))
    }

    @Test
    fun `an open record type's name carried gives the caller's fields back, written as a result hides them`() {
        assertEquals("ca 5 hi", run("""
            use people::{ carried, hidden }
            let c = carried { r = { name = "n", age = 5 } }
            let h = hidden { r = { name = "n", age = 6 } }
            "$d(c.name) $d(c.age.to_str {}) $d(h.name)"
        """))
    }

    @Test
    fun `the same programs run in the functions' own module`() {
        assertEquals("ex a2 ca 5 x 7", run(people.trimIndent() + "\n" + """
            let main_value = do
                let c = carried { r = { name = "n", age = 5 } }
                let m = mix { a = { name = "a", n = 7 }, b = { name = "b", n = 8 } }
                "$d((extra {}).name) $d((arms { r = { name = "q" }, b = False }).name) $d(c.name) $d(c.age.to_str {}) $d(m.x.name) $d(m.x.n.to_str {})"
            main_value
        """.trimIndent()))
    }
}
