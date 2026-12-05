package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeCheckResult
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleTypeChecker
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.Source
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The no-name-dispatch rule, end to end: a NAME is never identity at the dispatch layer.
 *
 * Ported from the deleted old-core `NoNameDispatchCapstoneTest`, which drove the old
 * `DispatchResolver` on synthetic buckets. These are the same five cases as programs
 * split into modules, type-checked by the current core and run. One program per test,
 * so no earlier program warms the checker for a later one.
 */
class NoNameDispatchTest {

    @TempDir lateinit var root: Path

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

    /** `a::Widget` and `b::Widget`: one name, one shape, two declarations, each with its own `render`. */
    private fun twoWidgets() {
        write("a", """
            pub type Widget = { n: Int }
            impl Widget where { render = { it } -> "a" }
        """)
        write("b", """
            pub type Widget = { n: Int }
            impl Widget where { render = { it } -> "b" }
        """)
        // b's Widget is used where only b's is in scope; its impl is still loaded into main's program.
        write("bb", """
            use b::{Widget}
            pub let rb = {} -> do
              let w: Widget = { n = 2 }
              w.render {}
        """)
    }

    @Test
    fun `same-name different-identity inherent impls do not cross-dispatch`() {
        // Both impls are loaded into one program. Keyed by the bare name `Widget` (read in the
        // importer), the two impls collapsed onto one identity and the call was refused.
        twoWidgets()
        assertEquals("ab", run("""
            use a::{Widget}
            use bb::{rb}
            let wa: Widget = { n = 1 }
            "$(wa.render {})$(rb {})"
        """))
    }

    @Test
    fun `same-name different-identity impls do not cross-dispatch, whichever module loads first`() {
        twoWidgets()
        assertEquals("ba", run("""
            use bb::{rb}
            use a::{Widget}
            let wa: Widget = { n = 1 }
            "$(rb {})$(wa.render {})"
        """))
    }

    /**
     * One declaration under different spellings — qualified, imported bare, and adopted by shape — is one
     * identity, and dispatches to its impl. (The old case was a different-name alias; `type Gadget = Widget`
     * is now refused outright, V0713, so a spelling is what is left of "rename-safe".)
     */
    @Test
    fun `one declaration under any spelling dispatches to its impl`() {
        twoWidgets()
        assertEquals("aaa", run("""
            use a
            use a::{Widget}
            let q: a::Widget = { n = 1 }
            let w: Widget = { n = 2 }
            let adopted = { n = 3 }
            "$(q.render {})$(w.render {})$(adopted.render {})"
        """))
    }

    @Test
    fun `a receiver of another declared type does not get an impl by its shape`() {
        // `e::Thing` has `a::Widget`'s shape but not its identity: `render` is not Thing's.
        write("a", """
            pub type Widget = { n: Int }
            impl Widget where { render = { it } -> "a" }
        """)
        write("e", "pub type Thing = { n: Int }")
        val ex = assertThrows<TypeCheckError> {
            check("""
                use a::{Widget}
                use e
                let t: e::Thing = { n = 1 }
                t.render {}
            """)
        }
        assertTrue(ex.message.contains("No inherent method 'render' for type 'e::Thing'"), ex.message)
    }

    /**
     * KNOWN BUG (found porting this test, 2026-12-05), not a dispatch one: with `a` and `c` both loaded, `c`'s
     * `Widget` — spelled bare after `use c::{Widget}`, or `c::Widget` — is typed as `a::Widget`, so `render`
     * runs a's impl ("a") or, with another shape, the annotation is refused. Type resolution keys a declared
     * type on its bare name across loaded modules. Enable when that is fixed.
     */
    @org.junit.jupiter.api.Disabled("same-named types from two loaded modules resolve to one: see the note")
    @Test
    fun `a receiver of a same-named declared type with no impl does not get the other's`() {
        write("a", """
            pub type Widget = { n: Int }
            impl Widget where { render = { it } -> "a" }
        """)
        write("c", "pub type Widget = { n: Int }")
        write("cc", """
            use a
            use c::{Widget}
            pub let rc = {} -> do
              let w: Widget = { n = 1 }
              w.render {}
        """)
        val ex = assertThrows<TypeCheckError> { check("use cc::{rc}\nrc {}") }
        assertTrue(ex.message.contains("No inherent method 'render'"), ex.message)
    }

    private fun twoRanks() {
        write("p", """
            pub type Item = { kg: Int }
            ability Price for 'a where { rank: { it: 'a } -> Str }
            impl Price for Item where { rank = { it } -> "price" }
        """)
        write("w", """
            use p::{Item}
            ability Weigh for 'a where { rank: { it: 'a } -> Str }
            impl Weigh for Item where { rank = { it } -> "weigh" }
        """)
    }

    /**
     * `Weigh.rank { it = x }` names its ability while `Price`, loaded too, also declares `rank`. The call
     * may resolve to Weigh, or be refused as T0216 — what it may never do is run Price's impl. (The old
     * core resolved it to Weigh; the current one refuses it and hints at `x.rank {}`.)
     */
    @Test
    fun `a qualified call never dispatches to the other ability declaring the operation`() {
        twoRanks()
        val outcome = try {
            run("""
                use p::{Item}
                use w::{Weigh}
                let x: Item = { kg = 1 }
                Weigh.rank { it = x }
            """)
        } catch (e: TypeCheckError) {
            assertEquals(ErrorCode.T0216_AMBIGUOUS_DISPATCH, e.code, e.message)
            "refused"
        }
        assertTrue(outcome == "weigh" || outcome == "refused", "dispatched to $outcome")
    }

    /** Unqualified, the ability in scope decides — never the registry's order. Both ways round. */
    @Test
    fun `an unqualified call dispatches to the ability in scope - Weigh`() {
        twoRanks()
        assertEquals("weigh", run("""
            use p::{Item}
            use w::{Weigh}
            let x: Item = { kg = 1 }
            x.rank {}
        """))
    }

    @Test
    fun `an unqualified call dispatches to the ability in scope - Price`() {
        twoRanks()
        write("w2", """
            use p::{Item}
            use w
            pub let item: Item = { kg = 1 }
        """)
        assertEquals("price", run("""
            use p::{Item, Price}
            use w2::{item}
            item.rank {}
        """))
    }
}
