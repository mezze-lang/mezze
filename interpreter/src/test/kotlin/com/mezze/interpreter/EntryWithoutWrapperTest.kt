package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.ast.MagicParams
import com.mezze.language.parser.MezzeParser
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleTypeChecker
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.Source
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * A configured entry runs once, whether or not the closure carries the
 * module's `__entry__` wrapper.
 *
 * The runtime runs the wrapper for its side effect (it binds the module's
 * top-level values) and then invokes the entry by hash. A closure without the
 * wrapper used to run the ENTRY's body in the wrapper's place, then invoke the
 * entry — so every effect in `main` happened twice.
 */
class EntryWithoutWrapperTest {

    @TempDir
    lateinit var root: Path

    private val program = """
        use std::effects::log::{println, Console}

        let main = {} -> perform Console in println { msg = "ran" }
    """.trimIndent() + "\n"

    private var performers: List<Array<String>> = emptyList()

    private fun compile(): List<FunctionIR> {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
        val file = root.resolve("src/main.mz")
        Files.createDirectories(file.parent)
        Files.writeString(file, program)
        val parsed = MezzeParser().parseParsedModule(program, file.toString())
        val checked = TypeChecker().typeCheck(parsed, root.resolve("src"), true, null)
        performers = checked.performerRecords
        return checked.loweredFunctions
    }

    /** Run [functions] with `main` as the configured entry; what it printed. */
    private fun runWithEntry(functions: List<FunctionIR>): String {
        val main = functions.single { it.name == "main" }
        val engine = Engine.newBuilder()
            .allowExperimentalOptions(true)
            .option("engine.WarnInterpreterOnly", "false")
            .option("engine.Compilation", "false")
            .build()
        val captured = ByteArrayOutputStream()
        val realOut = System.out
        val context = Context.newBuilder(MezzeLanguage.ID)
            .engine(engine).allowAllAccess(true).allowExperimentalOptions(true)
            .out(captured).build()
        try {
            System.setOut(PrintStream(captured, true))
            MezzeLanguage.clearLastResult()
            MezzeLanguage.setFunctionsForDirectExecution(functions, performers, root, main.hash.hex)
            context.eval(Source.newBuilder(MezzeLanguage.ID, "", "<test>").buildLiteral())
        } finally {
            System.setOut(realOut)
            try { context.close(true) } catch (_: Exception) {}
            try { engine.close() } catch (_: Exception) {}
        }
        return captured.toString()
    }

    private fun timesRan(out: String) = Regex("\\bran\\b").findAll(out).count()

    @Test
    @Timeout(180)
    fun `with the wrapper, the entry runs once`() {
        val functions = compile()
        assertTrue(functions.any { it.name == MagicParams.ENTRY_FN }, "the module has its wrapper")
        val out = runWithEntry(functions)
        assertEquals(1, timesRan(out), out)
    }

    @Test
    @Timeout(180)
    fun `without the wrapper, the entry still runs once`() {
        val functions = compile().filter { it.name != MagicParams.ENTRY_FN }
        val out = runWithEntry(functions)
        assertEquals(1, timesRan(out), out)
    }
}
