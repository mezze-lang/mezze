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
 * Functions whose constraints carry associated types (`sq : { r: 'a } with …, NumMul Int 'c having 'out = 'b -> 'b`),
 * called beside their definitions, through an import, and through an import with the modules already checked: each
 * runs to the same result. An importer dropped the associated type of a constraint whose first argument the scheme
 * fixed, so `sq { r = 2 }` was `'a` there and anything done with it was refused or left unsettled.
 */
class AssocTypeAcrossModulesTest {

    @TempDir lateinit var root: Path

    private val lib = """
        ability Conv 'k for 'a having 'out where {
          conv: { it: 'a, k: 'k } -> 'out
        }

        impl Conv Int for Int having 'out = Str where {
          conv = { it, k } -> "int"
        }

        impl Conv Int for Float having 'out = Bool where {
          conv = { it, k } -> True
        }

        pub let sq = { r } -> r * r * 3
        pub let fsq = { r } -> r * r * 3.0
        pub let chain = { a, b } -> a * b + a * 2 - b
        pub let conv_of = { x } -> Conv.conv { it = x, k = 1 }
        pub let via = { y } -> conv_of { x = y }
        pub let inner = { v } -> v * 2 + 1
        pub let outer = { w } -> inner { v = w } * 3
    """.trimIndent()

    private val uses = """
        let a = sq { r = 2 } + 1
        let b = fsq { r = 2.0 } + 0.5
        let c = chain { a = 2, b = 3 }
        let d = conv_of { x = 1 }
        let e = match via { y = 2.0 } is
          True -> "yes"
          False -> "no"
        let f = outer { w = 4 }
        "${'$'}(a.to_str {}) ${'$'}(b.to_str {}) ${'$'}(c.to_str {}) ${'$'}(d) ${'$'}(e) ${'$'}(f.to_str {})"
    """.trimIndent()

    private val expected = "13 12.5 7 int yes 27"

    private fun write(module: String, body: String) {
        val file = root.resolve("src").resolve("$module.mz")
        Files.createDirectories(file.parent)
        Files.writeString(file, body)
    }

    private fun run(main: String, warm: Boolean = false): Any? {
        if (!warm) {
            ModuleResolver.clearCache()
            TypeChecker.clearCache()
            ModuleTypeChecker.clearCache()
        }
        ModuleTypeChecker.clearTypeCheckingStack()
        write("lib", lib)
        write("main", main)
        val parsed = MezzeParser().parseParsedModule(main, root.resolve("src/main.mz").toString())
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

    private val imported = "use lib::{ sq, fsq, chain, conv_of, via, outer }\n$uses"

    @Test
    fun `beside the functions`() {
        assertEquals(expected, run(lib + "\n" + uses))
    }

    @Test
    fun `through an import`() {
        assertEquals(expected, run(imported))
    }

    @Test
    fun `through an import with the modules already checked`() {
        run(imported)
        assertEquals(expected, run(imported, warm = true))
    }
}
