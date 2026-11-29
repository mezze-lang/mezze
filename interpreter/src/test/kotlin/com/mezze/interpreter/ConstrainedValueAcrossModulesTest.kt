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
        newCoreOnly()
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

    /** The current core takes an impl for the value where it is written; with two for Int it has no answer to compare. */
    private fun newCoreOnly() = org.junit.jupiter.api.Assumptions.assumeTrue(
        com.mezze.language.typechecker.core.CoreSwitch.mode == com.mezze.language.typechecker.core.CoreSwitch.Mode.NEW)

    @Test
    fun `the exporter keeps the constraint on the value`() {
        newCoreOnly()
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
}
