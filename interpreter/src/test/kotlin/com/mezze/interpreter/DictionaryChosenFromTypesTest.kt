package com.mezze.interpreter

import com.mezze.interpreter.runtime.MezzeLanguage
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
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
 * Which impl an ability operation runs is chosen from the types where the program is compiled, and nowhere else.
 *
 * The runtime used to answer a dictionary nobody passed from a table keyed by the operation's NAME — `add` was Int
 * addition, `eq` was equality of representations — so a function that asks an ability of its argument, handed on as a
 * value, ran the primitive operation whatever the type's own impl said. `Money` adds a thousand to every sum: a sum
 * of two that does not show it was not `Money`'s.
 */
class DictionaryChosenFromTypesTest {
    private val money = """
        use std::abilities::numeric::{ NumAdd }
        newtype Money = Int
        impl NumAdd Money for Money having 'out = Money where {
          add = { it, r } -> match it is
            Money.(a) -> match r is
              Money.(b) -> Money.(a + b + 1000)
        }
        let un = { m } -> match m is
          Money.(a) -> a
        let twice = { x } -> x + x
    """.trimIndent()

    private fun run(body: String): String = MezzeTestHelper.run(money + "\n" + body.trimIndent()).toString()

    @Test
    fun `a function handed to another as a value adds by its argument's own impl`() = assertEquals("[1002, 4]", run("""
        let apply = { f, v } -> f { x = v }
        [un { m = apply { f = twice, v = Money.(1) } }, apply { f = twice, v = 2 }]
    """))

    @Test
    fun `a function kept in a sequence adds by its argument's own impl`() = assertEquals("[1002]", run("""
        let fs = [twice]
        fs.map { f = { x } -> un { m = x { x = Money.(1) } } }
    """))

    @Test
    fun `a function kept in a record adds by its argument's own impl`() = assertEquals("1002", run("""
        let r = { go = twice }
        un { m = r.go { x = Money.(1) } }
    """))

    @Test
    fun `a function bound to a local name adds by its argument's own impl`() = assertEquals("1002", run("""
        let main = {} -> do
          let t = twice
          let f = { m } -> t { x = m }
          un { m = f { m = Money.(1) } }
        main {}
    """))

    /** `id { f = twice }` is a function a call made, and keeps `twice`'s constraint: each use is at the type it settles. */
    @Test
    fun `a function a call made adds by the impl each use settles`() = assertEquals("[1002, 4, 3.0]", run("""
        let id = { f } -> f
        let twice2 = id { f = twice }
        [un { m = twice2 { x = Money.(1) } }.to_str {}, twice2 { x = 2 }.to_str {}, twice2 { x = 1.5 }.to_str {}]
    """))

    /** The type between the two functions is in no parameter and no result: only the constraints name it. */
    @Test
    fun `two functions composed run each at the type the use settles`() = assertEquals("[20, 13.0]", run("""
        let double = { x } -> x * 2
        let add_ten = { x } -> x + 10
        let compose = { f, g } -> { x } -> f { x = g { x = x } }
        let double_and_add = compose { f = add_ten, g = double }
        [double_and_add { x = 5 }.to_str {}, double_and_add { x = 1.5 }.to_str {}]
    """))

    /** Made once, where the `let` stands: one function at the one type its uses there settle. */
    @Test
    fun `a function a call made inside a function is one function at one type`() {
        assertEquals("20", run("""
            let double = { x } -> x * 2
            let add_ten = { x } -> x + 10
            let compose = { f, g } -> { x } -> f { x = g { x = x } }
            let main = {} -> do
              let h = compose { f = add_ten, g = double }
              h { x = 5 }
            main {}
        """))
        val refused = runCatching { run("""
            let double = { x } -> x * 2
            let add_ten = { x } -> x + 10
            let compose = { f, g } -> { x } -> f { x = g { x = x } }
            let main = {} -> do
              let h = compose { f = add_ten, g = double }
              [h { x = 5 }.to_str {}, h { x = 1.5 }.to_str {}]
            main {}
        """) }.exceptionOrNull()?.message ?: ""
        assertTrue("must be Int, but this is Float" in refused, refused)
    }

    @TempDir lateinit var root: Path

    /**
     * What a type holds is asked of its declaration by identity. `keys` declares a newtype `Key` that writes its
     * equality and hash; this module declares a record of the same name. A record holding the imported `Key` is
     * bucketed by that `Key`'s own hash — a lookup of the NAME found this module's record, which holds no newtype,
     * and the set bucketed the two by their representation.
     */
    @Test
    fun `a set of records holding another module's newtype buckets by it though this module declares a type of its name`() {
        Files.createDirectories(root.resolve("src"))
        Files.writeString(root.resolve("src/keys.mz"), """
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
            pub let key = { n } -> Key.(n)
        """.trimIndent())
        val main = """
            use keys::{ key }
            use std::collections::set
            use std::collections::map
            use std::collections::seq
            type Key = { n: Int }
            [set::size { s = set::from_seq { xs = [{ k = key { n = 11 } }, { k = key { n = 12 } }] } },
             map::size { m = seq::to_map { xs = [{ k = { k = key { n = 11 } }, v = 1 }, { k = { k = key { n = 12 } }, v = 2 }] } }]
        """.trimIndent()
        ModuleResolver.clearCache(); TypeChecker.clearCache(); ModuleTypeChecker.clearCache(); ModuleTypeChecker.clearTypeCheckingStack()
        Files.writeString(root.resolve("src/main.mz"), main)
        val checked = TypeChecker().typeCheck(MezzeParser().parseParsedModule(main, root.resolve("src/main.mz").toString()), root.resolve("src"), true, null)
        val engine = Engine.newBuilder().allowExperimentalOptions(true).option("engine.WarnInterpreterOnly", "false").option("engine.Compilation", "false").build()
        val context = Context.newBuilder(MezzeLanguage.ID).engine(engine).allowAllAccess(true).allowExperimentalOptions(true).build()
        try {
            MezzeLanguage.clearLastResult()
            MezzeLanguage.setFunctionsForDirectExecution(checked.loweredFunctions, checked.performerRecords, root)
            context.eval(Source.newBuilder(MezzeLanguage.ID, "", "<test>").buildLiteral())
            assertEquals("[1, 1]", MezzeLanguage.getLastExecutionResult().toString())
        } finally {
            try { context.close(true) } catch (_: Exception) {}
            try { engine.close() } catch (_: Exception) {}
        }
    }
}
