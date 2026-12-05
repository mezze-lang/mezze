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
     * `c::Widget` is a different declaration from `a::Widget` (another shape), and `render` is only a's.
     * Spelled bare after `use c::{Widget}`, or `c::Widget`, it is c's whatever order the `use` lines come in:
     * keyed by its bare name, the importer's type table held whichever import came last, so `use a` written
     * after `use c::{Widget}` turned `Widget` into a's.
     *
     * (A `c` declaring `pub type Widget = { n: Int }` exactly as `a` does declares the SAME type — a type's
     * identity is its name and its structure, the module salting only `newtype` — so a's impl does apply there.)
     */
    @Test
    fun `a receiver of a same-named declared type with no impl does not get the other's`() {
        val orders = listOf("use a\nuse c::{Widget}", "use c::{Widget}\nuse a", "use c\nuse a", "use a\nuse c")
        for ((i, uses) in orders.withIndex()) {
            write("a", """
                pub type Widget = { n: Int }
                impl Widget where { render = { it } -> "a" }
            """)
            write("c", "pub type Widget = { n: Int, k: Int }")
            val spelled = if (uses.contains("{Widget}")) "Widget" else "c::Widget"
            write("cc$i", uses + "\npub let rc = {} -> do\n  let w: $spelled = { n = 1, k = 2 }\n  w.render {}")
            val ex = assertThrows<TypeCheckError>("$uses / $spelled") { check("use cc$i::{rc}\nrc {}") }
            assertTrue(ex.message.contains("render"), "$uses: ${ex.message}")
            assertEquals(ErrorCode.T0205_FIELD_NOT_FOUND, ex.code, "$uses: ${ex.message}")
        }
    }

    /** `a::Widget` written qualified beside `use d`, whose `Widget` is another declaration: each spelling is its own. */
    @Test
    fun `a qualified type annotation means its module's type beside a same-named import`() {
        write("a", "pub type Widget = { n: Int }")
        write("d", "pub type Widget = { m: Int }")
        write("f", "pub type Widget = { k: Int }")
        assertEquals("3", run("""
            use a
            use d
            use f
            let wa: a::Widget = { n = 1 }
            let wd: d::Widget = { m = 2 }
            "$(wa.n + wd.m)"
        """))
    }

    /** A type this module declares is what its bare name means here, not one `use a` brought along. */
    @Test
    fun `a local type outranks a same-named type a module import brings along`() {
        write("a", "pub type Widget = { n: Int }")
        assertEquals("1", run("""
            use a
            type Widget = { k: Int }
            let w: Widget = { k = 1 }
            "$(w.k)"
        """))
    }

    /** Two module imports each bringing a different `Widget`, neither named: a bare `Widget` is refused, never picked. */
    @Test
    fun `a bare type two module imports bring in is ambiguous`() {
        write("a", "pub type Widget = { n: Int }")
        write("d", "pub type Widget = { m: Int }")
        // At the top level, and inside a handled body (which the check for written types once never walked).
        val bodies = listOf(
            "let w: Widget = { m = 1 }\nw.m",
            "use std::effects::log::{ Console }\nlet f = {} -> perform Console in do\n  let v: Widget = { m = 1 }\n  v.m\nf {}",
        )
        for (uses in listOf("use a\nuse d", "use d\nuse a")) for (body in bodies) {
            val ex = assertThrows<TypeCheckError>("$uses / $body") { check("$uses\n$body") }
            assertEquals(ErrorCode.M0805_AMBIGUOUS_MODULE, ex.code, ex.message)
            assertTrue(ex.message.contains("'Widget' is ambiguous") && ex.message.contains("'a'") && ex.message.contains("'d'"), ex.message)
        }
    }

    /** `use a::{Widget}` and `use d::{Widget}`, different declarations: refused at the imports, whichever is used. */
    @Test
    fun `two imports naming different types of one name are refused`() {
        write("a", "pub type Widget = { n: Int }")
        write("d", "pub type Widget = { m: Int }")
        val ex = assertThrows<TypeCheckError> {
            check("use a::{Widget}\nuse d::{Widget}\nlet w: Widget = { m = 1 }\nw.m")
        }
        assertEquals(ErrorCode.M0805_AMBIGUOUS_MODULE, ex.code, ex.message)
        assertTrue(ex.message.contains("type named 'Widget'"), ex.message)
    }

    /** The same for a value: `use a::{foo}` and `use d::{foo}` used to run whichever line came last. */
    @Test
    fun `two imports naming different values of one name are refused`() {
        write("a", "pub let foo = {} -> \"a\"")
        write("d", "pub let foo = {} -> \"d\"")
        val ex = assertThrows<TypeCheckError> { check("use a::{foo}\nuse d::{foo}\nfoo {}") }
        assertEquals(ErrorCode.M0805_AMBIGUOUS_MODULE, ex.code, ex.message)
        assertTrue(ex.message.contains("value named 'foo'"), ex.message)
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
     * `Weigh.rank { it = x }` names its ability while `Price`, loaded too, also declares `rank`. Naming the
     * ability is not ambiguous: the call runs Weigh's impl. (It was refused as T0216 for a while.)
     */
    @Test
    fun `a qualified call dispatches to the ability it names`() {
        twoRanks()
        assertEquals("weigh", run("""
            use p::{Item}
            use w::{Weigh}
            let x: Item = { kg = 1 }
            Weigh.rank { it = x }
        """))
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
