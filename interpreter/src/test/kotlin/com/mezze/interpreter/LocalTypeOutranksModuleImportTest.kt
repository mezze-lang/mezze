package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckError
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
 * A type this module DECLARES is what its bare name means here. A whole-module import (`use a`) merely brings
 * `a`'s names along, and does not replace a local declaration of the same name; a name written in a `use` group
 * beside a local declaration of it is a conflict, refused.
 *
 * What makes the first rule safe is that another module's declarations mean, here, what their names meant where
 * they were written: an imported record's field, an imported ability's operation, a shape impl the compiler writes
 * for a value holding another module's type — none is read through this module's names.
 */
class LocalTypeOutranksModuleImportTest {

    @TempDir lateinit var root: Path

    private fun write(modules: Map<String, String>, main: String) {
        Files.createDirectories(root.resolve("src"))
        for ((name, src) in modules) Files.writeString(root.resolve("src/$name.mz"), src.trimIndent())
        Files.writeString(root.resolve("src/main.mz"), main.trimIndent())
        ModuleResolver.clearCache(); TypeChecker.clearCache(); ModuleTypeChecker.clearCache(); ModuleTypeChecker.clearTypeCheckingStack()
    }

    private fun check(modules: Map<String, String>, main: String) =
        write(modules, main).let {
            TypeChecker().typeCheck(MezzeParser().parseParsedModule(main.trimIndent(), root.resolve("src/main.mz").toString()), root.resolve("src"), true, null)
        }

    private fun refusal(modules: Map<String, String>, main: String): TypeCheckError =
        runCatching { check(modules, main) }.exceptionOrNull() as? TypeCheckError
            ?: error("expected the program to be refused")

    private fun run(modules: Map<String, String>, main: String): String {
        val checked = check(modules, main)
        val engine = Engine.newBuilder().allowExperimentalOptions(true).option("engine.WarnInterpreterOnly", "false").option("engine.Compilation", "false").build()
        val context = Context.newBuilder(MezzeLanguage.ID).engine(engine).allowAllAccess(true).allowExperimentalOptions(true).build()
        try {
            MezzeLanguage.clearLastResult()
            MezzeLanguage.setFunctionsForDirectExecution(checked.loweredFunctions, checked.performerRecords, root)
            context.eval(Source.newBuilder(MezzeLanguage.ID, "", "<test>").buildLiteral())
            return MezzeLanguage.getLastExecutionResult().toString()
        } finally {
            try { context.close(true) } catch (_: Exception) {}
            try { engine.close() } catch (_: Exception) {}
        }
    }

    private val widgets = mapOf("a" to """
        pub type Widget = { n: Int }
        impl Widget where { render = { it } -> "a" }
    """)

    @Test
    fun `a local type outranks the same name a whole-module import brought along`() {
        assertEquals("1", run(widgets, """
            use a
            type Widget = { k: Int }
            let w: Widget = { k = 1 }
            w.k
        """))
    }

    @Test
    fun `the imported type is still reachable by its qualified name`() {
        assertEquals("2", run(widgets, """
            use a
            type Widget = { k: Int }
            let w: a::Widget = { n = 2 }
            w.n
        """))
    }

    @Test
    fun `a name written in a use group beside a local declaration of it is refused`() {
        val e = refusal(widgets, """
            use a::{Widget}
            type Widget = { k: Int }
            let w: Widget = { k = 1 }
            w.k
        """)
        assertTrue("Widget" in (e.message ?: ""), e.message)
    }

    /**
     * `keys::Entry`'s field is `keys`' newtype `Key`. Read through this module's names, the field became the local
     * record `Key`, and a value `keys` built no longer fit the annotation naming its own type.
     */
    @Test
    fun `an imported record's field means the type it named where it was declared`() {
        assertEquals("[1, 11]", run(mapOf("keys" to """
            use std::abilities::compare::{ Eq, Hash }
            pub newtype Key = Int
            impl Hash for Key where { hash = {it} -> match it is
              Key.(a) -> a / 10 }
            impl Eq for Key where {
              eq = {it, r} -> match it is
                Key.(a) -> match r is
                  Key.(b) -> a / 10 == b / 10,
              neq = {it, r} -> it.eq {r = r}.not {}
            }
            pub type Entry = { k: Key }
            pub let entry = { n } -> { k = Key.(n) }
            pub let n_of = { e: Entry } -> match e.k is
              Key.(a) -> a
        """), """
            use keys
            use std::collections::set
            type Key = { n: Int }
            let a: Entry = keys::entry { n = 11 }
            let b: Entry = keys::entry { n = 12 }
            [set::size { s = set::from_seq { xs = [a, b] } }, keys::n_of { e = a }]
        """))
    }
}
