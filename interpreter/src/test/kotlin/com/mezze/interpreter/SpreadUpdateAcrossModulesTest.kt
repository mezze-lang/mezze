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
 * An unannotated record update — `{ r, new_name } -> { ...r, name = new_name }` — imported and run: the fields
 * the caller's record has beyond `name` come back with it, as they do from a call in the function's own module.
 * The importer was rejected (T0201 "unexpected 'age'") while the export closed the row.
 */
class SpreadUpdateAcrossModulesTest {

    @TempDir lateinit var root: Path

    private val people = """
        pub let update_name = { r, new_name } -> { ...r, name = new_name }
        pub let update_age = { r, new_age } -> { ...r, age = new_age }
        pub let get_name = { r } -> r.name
        pub let named: { r: { name: Str, ...'p } } -> { name: Str, ...'p } = { r } -> { ...r, name = "x" }
        pub let bare = { r: { name: Str, ... } } -> { ...r, name = "y" }
        pub let wrapped = { r } -> { inner = { ...r, name = "w" } }
        pub let rename_owner = { r, n } -> { ...r, owner = update_name { r = r.owner, new_name = n } }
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

    @Test
    fun `an imported update keeps the caller's other fields`() {
        assertEquals("Bo 3 Oslo", run("""
            use people::{ update_name }
            let p = update_name { r = { name = "Al", age = 3, city = "Oslo" }, new_name = "Bo" }
            "${'$'}(p.name) ${'$'}(p.age.to_str {}) ${'$'}(p.city)"
        """))
    }

    @Test
    fun `a written row, named or bare, carries the caller's fields through an import`() {
        assertEquals("x 1 y 2", run("""
            use people::{ named, bare }
            let a = named { r = { name = "a", n = 1 } }
            let b = bare { r = { name = "b", n = 2 } }
            "${'$'}(a.name) ${'$'}(a.n.to_str {}) ${'$'}(b.name) ${'$'}(b.n.to_str {})"
        """))
    }

    @Test
    fun `a record returned inside another, and a nested update, keep the caller's fields`() {
        assertEquals("w 3 B e", run("""
            use people::{ wrapped, rename_owner }
            let w = wrapped { r = { name = "a", age = 3 } }
            let o = rename_owner { r = { id = 1, owner = { name = "A", email = "e" } }, n = "B" }
            "${'$'}(w.inner.name) ${'$'}(w.inner.age.to_str {}) ${'$'}(o.owner.name) ${'$'}(o.owner.email)"
        """))
    }

    @Test
    fun `an imported field read takes a record with more fields`() {
        assertEquals("foo", run("""
            use people::{ get_name }
            get_name { r = { name = "foo", age = 6 } }
        """))
    }

    @Test
    fun `two imported updates composed in the importer keep the other fields`() {
        assertEquals("b 5 7", run("""
            use people::{ update_name, update_age }
            let both = { r } -> update_name { r = update_age { r, new_age = 5 }, new_name = "b" }
            let p = both { r = { name = "a", age = 2, id = 7 } }
            "${'$'}(p.name) ${'$'}(p.age.to_str {}) ${'$'}(p.id.to_str {})"
        """))
    }
}
