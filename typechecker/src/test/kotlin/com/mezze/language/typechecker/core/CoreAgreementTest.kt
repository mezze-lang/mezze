package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A program is judged the same whichever core judges it. A module the new core
 * does not handle goes to the current one whole, so wherever the two differ a
 * program's verdict would turn on an unrelated declaration elsewhere in its
 * file. Each case here is checked three ways — by the new core, by the current
 * core because the module holds a declaration the new one leaves to it, and by
 * the current core alone — and must come out the same: accepted or refused, and
 * every binding at the same type.
 */
class CoreAgreementTest {
    private class Judged(val error: TypeCheckError?, val types: Map<String, String>, val tree: String, val fallback: String?, val rejected: Boolean = false) {
        val accepted: Boolean get() = error == null
    }

    /** A declaration the new core leaves to the current one: with it, the module is the current core's. */
    private val poison = "\nlet poison_a = { poison_x } -> if poison_x == poison_x then poison_b { poison_x = poison_x } else 0\nlet poison_b = { poison_x } -> poison_a { poison_x = poison_x }\n"
    private val poisonReason = "constrained mutually recursive functions"
    private val poisonNames = setOf("poison_a", "poison_b")

    /** [text] with each type variable and row named by where it first appears: two types equal up to renaming read the same. */
    private fun normal(text: String): String {
        val names = HashMap<String, String>()
        return Regex("""'?\w+#-?\d+|(?:userOpen_)?row\d+""").replace(text.replace(Regex("""@(\w+)#[0-9a-f]{6}"""), "@$1")) { m ->
            names.getOrPut(m.value) { (if (m.value.contains("row")) "row" else "'v") + names.size }
        }
    }

    private fun judge(mode: CoreSwitch.Mode, code: String): Judged {
        val seen = ArrayList<CoreSwitch.Outcome>()
        val result = CoreSwitch.watching(mode, { seen += it }) {
            runCatching { TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get(".")) }
        }
        val failure = result.exceptionOrNull()
        if (failure != null && failure !is TypeCheckError) throw failure
        val typed = result.getOrNull()?.typedModule
        val types = typed?.decls.orEmpty().filterIsInstance<TypedLetDecl>().filter { it.name !in poisonNames && !it.name.startsWith("__") }
            .associate { it.name to normal(TypeText.of(it.scheme.type)) }
        return Judged(failure as TypeCheckError?, types, typed?.let { TreeDump.of(it) } ?: "", seen.lastOrNull()?.fallback, seen.lastOrNull()?.rejected == true)
    }

    /** [code] judged by each route, which must agree; the new core's own judgement is handed back. */
    private fun agree(code: String): Judged {
        val own = judge(CoreSwitch.Mode.NEW, code)
        val fellBack = judge(CoreSwitch.Mode.NEW, code.trimIndent() + poison)
        val current = judge(CoreSwitch.Mode.OLD, code)
        // By the poison's own reason, or — where the program is at fault before the poison is reached — as a program the new core rejected and could not word.
        assertTrue(fellBack.fallback == poisonReason || fellBack.fallback?.startsWith("a rejected program") == true, "the poisoned module is the current core's: ${fellBack.fallback}")
        if (own.accepted) assertNull(own.fallback, "the new core judges the module itself")
        // It reports the module itself, or — a fault it has no wording for yet — hands it back as one it rejected.
        else assertTrue(own.rejected || own.fallback?.startsWith("a rejected program") == true, "the new core refuses the module itself: ${own.fallback}")
        assertEquals(own.accepted, fellBack.accepted, "new core: ${own.error?.message}; fallen back: ${fellBack.error?.message}")
        assertEquals(own.accepted, current.accepted, "new core: ${own.error?.message}; current core: ${current.error?.message}")
        assertEquals(own.types, fellBack.types, "the new core's types against the fallen-back module's")
        assertEquals(own.types, current.types, "the new core's types against the current core's")
        assertEquals(fellBack.error?.code, current.error?.code)
        return own
    }

    @Test
    fun `a parameter read and then passed on keeps the fields its argument has`() {
        val j = agree(
            """
            let f = { r } -> do
              let _a = r.port
              let b = r
              b
            let main = {} -> (f { r = { port = 1, host = "h" } }).host
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertEquals("({} -> Str)", j.types["main"])
        // A field the argument does not have is still not there to read.
        val absent = agree(
            """
            let f = { r } -> do
              let _a = r.port
              let b = r
              b
            let main = {} -> (f { r = { port = 1, host = "h" } }).zzz
            """,
        )
        assertFalse(absent.accepted, "a field no one gave was read")
    }

    @Test
    fun `an impl's own type variable is not the body's to choose`() {
        val j = agree(
            """
            type Box 'a = { v: 'a }
            ability Weight for 'a where { weight: { it: 'a } -> Int }
            impl Weight for Box 'a where { weight = { it } -> it.v }
            let w = {} -> ({ v = "heavy" }).weight {}
            """,
        )
        assertFalse(j.accepted, "an impl written for every Box was accepted though it is right only for Box Int")
        // The same impl written for the one type its body is right for.
        val one = agree(
            """
            type Box 'a = { v: 'a }
            ability Weight for 'a where { weight: { it: 'a } -> Int }
            impl Weight for Box Int where { weight = { it } -> it.v }
            let w = { b: Box Int } -> b.weight {}
            """,
        )
        assertTrue(one.accepted, "${one.error?.message}")
    }

    @Test
    fun `a spread with no field read hands back the whole record`() {
        val j = agree(
            """
            let promote = { r } -> { ...r, port = 5 }
            let main = {} -> (promote { r = { host = "h", port = 1 } }).host
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertEquals("({} -> Str)", j.types["main"])
        for (route in listOf(CoreSwitch.Mode.NEW, CoreSwitch.Mode.OLD)) {
            val call = judge(route, "let promote = { r } -> { ...r, port = 5 }\nlet main = {} -> (promote { r = { host = \"h\", port = 1 } }).host")
                .tree.lines().first { it.trim().startsWith("Call ") }
            assertTrue(call.contains("{host: Str, port: Int}") || call.contains("{port: Int, host: Str}"), "the call's type under $route: $call")
        }
    }

    @Test
    fun `a spread bound by a let leaves its source open`() {
        val j = agree(
            """
            let f = { r } -> do
              let a = r.port
              let x = { ...r, port = a + 5 }
              x
            let main = {} -> (f { r = { host = "h", port = 1 } }).host
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertEquals("({} -> Str)", j.types["main"])
    }

    @Test
    fun `a field is read off a record after a let has spread it`() {
        val j = agree(
            """
            let f = { r } -> do
              let x = { ...r, port = 5 }
              let p = r.tls
              { x = x, p = p }
            let main = {} -> (f { r = { host = "h", port = 1, tls = True } }).x.host
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertEquals("({} -> Str)", j.types["main"])
    }

    @Test
    fun `a function that spreads through another keeps the record's other fields`() {
        val j = agree(
            """
            let bump = { r } -> { ...r, v = r.v + 1 }
            let twice = { r } -> bump { r = bump { r = r } }
            let get = { r } -> r.n.v
            let top = {} -> get { r = twice { r = { v = 3, n = { v = 2 } } } }
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertEquals("({} -> Int)", j.types["top"])
    }

    @Test
    fun `an inherent operation is typed by its whole body`() {
        val types = """
            type Money = { cents: Int }
            type Kind = | Small, Large |
            impl Money where {
              kind = { it } -> Large,
              pick = { it, r } -> if r then 1 else 2,
              implies = { it, r } -> if it.cents > 0 then r else True
            }
        """.trimIndent()
        val j = agree("$types\nlet k = { m: Money } -> m.kind {}\nlet p = { m: Money } -> m.pick { r = True }\nlet q = { m: Money, b } -> m.implies { r = b }")
        assertTrue(j.accepted, "${j.error?.message}")
        assertTrue(j.types.getValue("k").endsWith("@Kind)"), "kind's result: ${j.types["k"]}")
        assertEquals("({m: {cents: Int}@Money} -> Int)", j.types["p"])
        assertTrue(j.types.getValue("q").contains("b: |True, False|@!Bool"), "implies' parameter: ${j.types["q"]}")
        // What a branch says of a parameter is said of every call's argument.
        assertFalse(agree("$types\nlet p = { m: Money } -> m.pick { r = 1 }").accepted, "a condition was given an Int")
        assertFalse(agree("$types\nlet q = { m: Money } -> m.implies { r = 1 }").accepted, "a Bool branch was given an Int")
    }

    @Test
    fun `a generic inherent operation is each use's own`() {
        val j = agree(
            """
            type Box 'a = | Box { val: 'a } |
            impl Box 'a where { get = { it } -> match it is Box { val = v } -> v }
            let one = { b: Box Int } -> b.get {}
            let two = { b: Box Str } -> b.get {}
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertTrue(j.types.getValue("one").endsWith("-> Int)"), "${j.types["one"]}")
        assertTrue(j.types.getValue("two").endsWith("-> Str)"), "${j.types["two"]}")
    }

    @Test
    fun `a record pattern beside a case for anything else views part of its value`() {
        val j = agree(
            """
            let is_valid = {rect} ->
              match rect is
                {width, height} if width > 0 && height > 0 -> True
                _ -> False
            let r = {} -> is_valid { rect = { width = 10, height = 20, depth = 3 } }
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertNull(j.fallback, "the new core types it itself")
        assertTrue(j.types.getValue("is_valid").contains("height: Int |"), "the parameter's record is written open: ${j.types["is_valid"]}")
    }

    private val tick = """
        effect Tick where { tick: {} -> Int <Tick>, }
        impl Tick for T1 where {
          initialize_scope = {} -> {},
          finalize_scope = {} -> {},
          tick = {} -> 1,
        }
    """.trimIndent()

    @Test
    fun `promise_from performs what its setup performs`() {
        val j = agree(
            """
            use std::effects::async::{ Async, Promise, promise_from }
            let mk: {} -> Promise Int <Async> = {} -> promise_from { setup = { complete, fail, on_cancel } -> do
              Async.spawn { f = {} -> 1 }
              {} }
            let plain = {} -> promise_from { setup = { complete, fail, on_cancel } -> complete { val = 1 } }
            let main = {} -> {}
            """,
        )
        assertTrue(j.accepted, "a setup that performs Async: the call performs it: ${j.error?.message}")
        assertTrue(j.types["mk"]!!.contains("<Async"), "${j.types["mk"]}")
        assertTrue(!j.types["plain"]!!.contains("Async"), "a pure setup adds nothing: ${j.types["plain"]}")
    }

    @Test
    fun `with_cancellation performs Async, which its check of the token performs`() {
        val j = agree(
            """
            use std::effects::async::{ CancellationToken, with_cancellation }
            let guarded = { t: CancellationToken } -> with_cancellation { token = t, f = {} -> 1 }
            let main = {} -> {}
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertTrue(j.types["guarded"]!!.contains("<Async"), "${j.types["guarded"]}")
    }

    @Test
    fun `a variant holding functions has no Eq, whichever order its constructors come in`() {
        for (decl in listOf("| OnA { ids: [Int] }, OnB { fs: [{} -> Bool] } |", "| OnB { fs: [{} -> Bool] }, OnA { ids: [Int] } |")) {
            val j = agree(
                """
                use std::abilities::compare::{ Eq }
                pub type On = $decl
                let a = OnB { fs = [{} -> True] } == OnB { fs = [{} -> True] }
                let main = {} -> {}
                """,
            )
            assertFalse(j.accepted, "a function has no Eq: $decl")
        }
    }

    private val boxes = """
        type Box 'a = | B { v: 'a } |
        impl Box 'a where {
          get = { it } -> match it is
            B { v } -> v
        }
        impl Box (Box 'a) where {
          flatten = { it } -> match it is
            B { v } -> v
        }
        impl Box Int where {
          sum = { it } -> match it is
            B { v } -> v + 1
        }
        impl Box { fst: 'a, snd: 'b } where {
          unzip = { it } -> match it is
            B { v } -> { fsts = v.fst, snds = v.snd }
        }
    """.trimIndent()

    @Test
    fun `an inherent operation that works for one type only is refused`() {
        val j = agree(
            """
            type Box 'a = | B { v: 'a } |
            impl Box 'a where {
              flag = { it } -> match it is
                B { v } -> if v then 1 else 0
            }
            let main = {} -> {}
            """,
        )
        assertFalse(j.accepted)
        assertEquals("T0210", j.error?.code?.toString()?.take(5), "${j.error?.message}")
    }

    @Test
    fun `methods of impls for one type at particular arguments sit beside the generic impl`() {
        // `flatten`, `sum` and `unzip` are also the names of the stdlib's collection methods.
        val j = agree(
            boxes + """

            let a = (B { v = B { v = 1 } }).flatten {}
            let c = (B { v = 2 }).sum {}
            let u = (B { v = { fst = 1, snd = "x" } }).unzip {}
            let g = (B { v = "s" }).get {}
            let main = {} -> {}
            """,
        )
        assertTrue(j.accepted, "${j.error?.message}")
        assertEquals("Int", j.types["c"])
        assertEquals("{fsts: Int, snds: Str}", j.types["u"])
        assertEquals("Str", j.types["g"])
        assertTrue(j.types["a"]!!.endsWith("@Box[Int]"), "${j.types["a"]}")
    }

    @Test
    fun `a method of an impl for one type is not the method of another`() {
        val j = agree(boxes + "\n\nlet w = (B { v = \"x\" }).sum {}\nlet main = {} -> {}\n")
        assertFalse(j.accepted)
    }

    @Test
    fun `a variable two parameters write is one type`() {
        val ok = agree(
            """
            let pick = { a: 'a, b: 'a } -> a
            let main = {} -> pick { a = 1, b = 2 }
            """,
        )
        assertTrue(ok.accepted, "${ok.error?.message}")
        assertEquals("({a: 'v0, b: 'v0} -> 'v0)", ok.types["pick"])
        val bad = agree(
            """
            let pick = { a: 'a, b: 'a } -> a
            let main = {} -> pick { a = 1, b = "x" }
            """,
        )
        assertTrue(!bad.accepted, "an Int and a Str are not one type")
    }

    @Test
    fun `callbacks called by one function perform its row between them`() {
        val j = agree(
            """
            $tick
            let twice = { f, g } -> f {} + g {}
            let a = {} -> twice { f = {} -> 1, g = {} -> Tick.tick {} }
            let b = {} -> twice { f = {} -> Tick.tick {}, g = {} -> 1 }
            let c = {} -> twice { f = {} -> 2, g = {} -> 1 }
            let main = {} -> {}
            """,
        )
        assertTrue(j.accepted, "a pure callback beside one that performs: ${j.error?.message}")
        assertEquals("({} -> Int <Tick>)", j.types["a"]?.replace(Regex(" #Tick=[0-9a-f]+"), ""))
        assertEquals(j.types["a"], j.types["b"])
        assertEquals("({} -> Int)", j.types["c"])
    }
}
