package com.mezze.interpreter.regression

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
 * Effects and performers imported under another name RUN as the declarations they rename: the handler a renamed
 * performer installs takes the operations performed through a renamed effect, in this module and in the one that
 * declared a performer against its own name for the effect. See the typechecker's `EffectImportRenameTest` for the
 * checking side; this is the build-shaped run of the same programs.
 */
class EffectImportRenameRunTest {

    @TempDir lateinit var root: Path

    private fun write(module: String, body: String) {
        val file = root.resolve("src").resolve("$module.mz")
        Files.createDirectories(file.parent)
        Files.writeString(file, body.trimIndent())
    }

    /** Type-check against [root] and run the lowered program, the way a build does. */
    private fun run(main: String): Any? {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        ModuleTypeChecker.clearCache()
        ModuleTypeChecker.clearTypeCheckingStack()
        write("main", main)
        val parsed = MezzeParser().parseParsedModule(main.trimIndent(), root.resolve("src/main.mz").toString())
        val checked: TypeCheckResult = TypeChecker().typeCheck(parsed, root.resolve("src"), true, null)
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

    @Test
    fun `a renamed stdlib effect and renamed performers run as the declarations`() {
        val out = run("""
            use std::effects::exception::{ Exception as Failure, ExceptionToResult as ToResult }
            use std::effects::reader::{ Reader as Ctx, WithReader as Bind }

            let risky : { n: Int } -> Int <Failure having 'error = Str> = { n } ->
              if n > 3 then Failure.throw { error = "big" } else n

            let tag : {} -> Str <Ctx having 'a = Str> = {} -> Ctx.ask {}

            let main = {} -> perform Bind { val = "ctx" } in
              match perform ToResult in Ok { val = risky { n = 5 } } is
                Ok { val } -> "ok ${'$'}(tag {})"
                Err { error } -> "${'$'}(error) ${'$'}(tag {})"
            main {}
        """)
        assertEquals("big ctx", out)
    }

    @Test
    fun `a project effect renamed by each module, handled by a performer written against one name`() {
        write("audit", """
            effect Audit where { record: { n: Int } -> Int <Audit> }
        """)
        write("double", """
            use audit::{ Audit as Trail }

            impl Trail for Doubled where { record = { n } -> n * 2 }
        """)
        val out = run("""
            use audit::{ Audit as Book }
            use double::{ Doubled as Twice }

            let count : {} -> Int <Book> = {} -> Book.record { n = 21 }

            let main = {} -> perform Twice in count {}
            main {}
        """)
        assertEquals(42L, out)
    }
}
