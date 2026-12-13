package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckResult
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleTypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.Source
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * A `pub` value whose ability use nothing in its module settles keeps its constraint — `r : 'a with Convert 'a Int` —
 * and each importer's use settles it: the impl is the one that use's type chooses, in a program split into files and run.
 */
class ConstrainedValueAcrossModulesTest {

    @TempDir lateinit var root: Path

    private val conv = """
        use std::int
        ability Convert 'b for 'a where {
          convert : {it: 'a} -> 'b
        }
        impl Convert Str for Int where {
          convert = {it} -> int::to_str {n = it}
        }
        impl Convert Float for Int where {
          convert = {it} -> 1.5
        }
        pub let r = 42.convert {}
    """

    private fun write(module: String, body: String) {
        val file = root.resolve("src").resolve("$module.mz")
        Files.createDirectories(file.parent)
        Files.writeString(file, body.trimIndent())
    }

    private fun check(main: String): TypeCheckResult {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
        write("conv", conv)
        write("main", main)
        val parsed = MezzeParser().parseParsedModule(main.trimIndent(), root.resolve("src/main.mz").toString())
        return TypeChecker().typeCheck(parsed, root.resolve("src"), true, null)
    }

    private fun run(main: String): Any? {
        val checked = check(main)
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

    @Test
    fun `the exporter keeps the constraint on the value`() {
        val checked = check("use conv::{r, Convert}\nlet s: Str = r\ns")
        val module = checked.loadedModules.values.single { it.path.endsWith("conv.mz") }
        val r = module.decls.filterIsInstance<TypedLetDecl>().single { it.name == "r" }
        assertEquals("'a", prettyPrintType(r.scheme.type))
        assertEquals(1, r.scheme.abilityConstraints.size)
    }

    @Test
    fun `an importer's use at Str runs the Str impl`() {
        assertEquals("42", run("use conv::{r, Convert}\nlet s: Str = r\ns"))
    }

    @Test
    fun `two uses at two types run two impls`() {
        assertEquals(1.5, run("use conv::{r, Convert}\nlet s: Str = r\nlet f: Float = r\nf"))
    }

    // ---- beside the value, as through an import (USER 2026-12-13): each use chooses its own type, and runs its impl ----

    /** A third impl of [conv]'s ability, at Int. */
    private val third = "impl Convert Int for Int where {\n  convert = {it} -> it + 1\n}"

    /** Every kind of use, at every type, each shown in the result. */
    private val uses = """
        let s: Str = r
        let x: Float = r
        let n: Int = r
        let s2: Str = r
        let take = {v: Float} -> v
        let a = take {v = r}
        let g: {} -> Str = {} -> r
        let rec: {p: Str, q: Float, w: Int} = {p = r, q = r, w = r}
        let l: [Int] = [r, r]
        let lsum = seq::sum { xs = l }
        let k: Float = match 1 is
          1 -> r
          _ -> 2.5
        let t = r
        let ts: Str = t
        let ti: Int = t
        let f = {} -> r
        let fs: Str = f {}
        let fx: Float = f {}
        "${'$'}(s) ${'$'}(x.to_str {}) ${'$'}(n.to_str {}) ${'$'}(s2) ${'$'}(a.to_str {}) ${'$'}(g {}) ${'$'}(rec.p) ${'$'}(rec.q.to_str {}) ${'$'}(rec.w.to_str {}) ${'$'}(lsum.to_str {}) ${'$'}(k.to_str {}) ${'$'}(ts) ${'$'}(ti.to_str {}) ${'$'}(fs) ${'$'}(fx.to_str {})"
    """.trimIndent()

    private val expected = "42 1.5 43 42 1.5 42 42 1.5 43 86 1.5 42 43 42 1.5"

    /** The program in [main] with [conv] (and the third impl) in its own module, checked cold or with the modules checked already. */
    private fun runSplit(main: String, warm: Boolean = false): Any? =
        runChecked(if (warm) checkWarm(main) else checkWith(conv.trimIndent() + "\n" + third, main))

    private fun checkWith(lib: String, main: String): TypeCheckResult {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
        write("conv", lib)
        write("main", main)
        val parsed = MezzeParser().parseParsedModule(main.trimIndent(), root.resolve("src/main.mz").toString())
        return TypeChecker().typeCheck(parsed, root.resolve("src"), true, null)
    }

    private fun checkWarm(main: String): TypeCheckResult {
        ModuleTypeChecker.clearTypeCheckingStack()
        val parsed = MezzeParser().parseParsedModule(main.trimIndent(), root.resolve("src/main.mz").toString())
        return TypeChecker().typeCheck(parsed, root.resolve("src"), true, null)
    }

    private fun runChecked(checked: TypeCheckResult): Any? {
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

    /** One module holding the value and its uses: [conv]'s `pub let r` and the uses below it. */
    private fun same(body: String, head: String = ""): Any? = runChecked(checkWith("pub let unused_lib = 0", head + conv.trimIndent() + "\n" + third + "\n" + body))

    @Test
    fun `beside the value, a single use runs its impl`() {
        assertEquals("42", same("let s: Str = r\ns"))
        assertEquals(1.5, same("let x: Float = r\nx"))
    }

    @Test
    fun `beside the value, two uses at two types run two impls`() {
        assertEquals(1.5, same("let s: Str = r\nlet f: Float = r\nf"))
        assertEquals("42", same("let f: Float = r\nlet s: Str = r\ns"))
    }

    @Test
    fun `beside the value, three uses at three types run three impls`() {
        assertEquals("42 1.5 43", same("let s: Str = r\nlet x: Float = r\nlet n: Int = r\n\"${'$'}(s) ${'$'}(x.to_str {}) ${'$'}(n.to_str {})\""))
    }

    @Test
    fun `beside the value, every kind of use runs the impl its type chooses`() {
        assertEquals(expected, same(uses, "use std::collections::seq\n"))
    }

    @Test
    fun `through an import, every kind of use runs the impl its type chooses`() {
        assertEquals(expected, runSplit("use std::collections::seq\nuse conv::{r, Convert}\n$uses"))
    }

    @Test
    fun `through an import with the modules already checked, every kind of use runs the impl its type chooses`() {
        val main = "use std::collections::seq\nuse conv::{r, Convert}\n$uses"
        runSplit(main)
        assertEquals(expected, runSplit(main, warm = true))
    }
}
