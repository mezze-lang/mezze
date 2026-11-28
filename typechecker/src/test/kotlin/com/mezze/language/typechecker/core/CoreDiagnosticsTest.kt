package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A program the new core rejects is reported by the new core: the diagnostics
 * are the ones the current core gives — code, place, message, hints — and the
 * current core is never asked.
 */
class CoreDiagnosticsTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private class Told(val errors: List<TypeChecker.TypeCheckError>, val outcome: CoreSwitch.Outcome?, val currentCoreChecked: List<String?>, val result: TypeChecker.TypeCheckResult)

    private fun check(mode: CoreSwitch.Mode, code: String): Told {
        val seen = ArrayList<CoreSwitch.Outcome>()
        val (result, ran) = CoreSwitch.countingCurrentCore {
            CoreSwitch.watching(mode, { seen += it }) {
                TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))
            }
        }
        return Told((result as? TypeChecker.TypeCheckResult.Failure)?.errors.orEmpty(), seen.lastOrNull(), ran, result)
    }

    private fun shown(e: TypeChecker.TypeCheckError) = "${e.code} @${e.loc?.startLine}:${e.loc?.startCol}-${e.loc?.endLine}:${e.loc?.endCol} ${e.message} ${e.hints} ${e.fixHints}"

    /** The new core rejects [code] with the current core's diagnostics, whose first is [first], and the current core does not check the module. */
    private fun reportedByNew(code: String, first: String) {
        val old = check(CoreSwitch.Mode.OLD, code)
        setup()
        val new = check(CoreSwitch.Mode.NEW, code)
        assertTrue(old.errors.isNotEmpty(), "the current core rejects the program")
        assertTrue(old.errors.first().let { "${it.code.name.substringBefore('_')}: ${it.message}" }.startsWith(first), "the current core says: ${old.errors.first().code} ${old.errors.first().message}")
        assertNull(new.outcome?.fallback, "the module does not fall back")
        assertEquals(true, new.outcome?.rejected, "the new core rejected the module itself")
        // The module under test has no path; the modules it imports have theirs.
        assertTrue(null !in new.currentCoreChecked, "the current core was not asked about the module")
        assertEquals(old.errors.map(::shown), new.errors.map(::shown))
    }

    @Test
    fun `an element of another type`() = reportedByNew(
        """let xs = [1, "two", 3]""",
        "T0201: Seq element at index 1 has type Str but seq expects Int",
    )

    @Test
    fun `a value that is not what its annotation says`() = reportedByNew(
        """
        let n: Int = "five"
        """,
        "T0210: Type annotation mismatch for 'n': declared as Int but expression has type Str",
    )

    @Test
    fun `a function whose body is not what its annotation returns`() = reportedByNew(
        """
        let size: { s: Str } -> Int = { s } -> s
        """,
        "T0210: Type annotation mismatch for 'size': declared as { s: Str } -> Int but expression has type { s: Str } -> Str",
    )

    @Test
    fun `an argument of the wrong type`() = reportedByNew(
        """
        let add = { x: Int, y: Int } -> x
        let n = add { x = 1, y = "two" }
        """,
        "T0201: Field `y` expects Int but got Str in call to `add`",
    )

    @Test
    fun `an argument the function does not take`() = reportedByNew(
        """
        let add = { x: Int, y: Int } -> x
        let n = add { x = 1, y = 2, z = 3 }
        """,
        "T0203: Extra field(s) 'z' in call to 'add'. Function expects fields: x, y",
    )

    @Test
    fun `a name nothing defines, with what it may have been meant as`() = reportedByNew(
        """
        let total = 1
        let n = totl
        """,
        "V0702: Undefined variable or function: totl. Did you mean: total",
    )

    @Test
    fun `an interpolated value that is not a string`() = reportedByNew(
        """
        let n = 5
        let s = "n is ${'$'}(n)"
        """,
        "T0201: String interpolation requires String type, but expression has type Int",
    )

    @Test
    fun `branches of different types`() = reportedByNew(
        """
        let pick = { b: Bool } -> if b then 1 else "one"
        """,
        "T0201: Type mismatch",
    )

    @Test
    fun `a local annotation its value does not meet`() = reportedByNew(
        """
        let f = {} -> do
          let n: Int = "five"
          n
        """,
        "T0201: Type annotation mismatch for 'let binding in do block': declared as Int but expression has type Str",
    )

    @Test
    fun `an operator no impl is for, in a module with another fault`() = reportedByNew(
        """
        let a: Int = "x"
        let n = 1 + "two"
        """,
        "T0210: Type annotation mismatch for 'a'",
    )

    @Test
    fun `an operator's result used as another type is reported at the operator`() = reportedByNew(
        """
        let s: Str = 1 + 2
        """,
        "T0201: Type mismatch for associated type 'out': expected Int but got Str",
    )

    @Test
    fun `a field given twice, a parameter named twice`() {
        reportedByNew("""let r = { a = 1, a = 2 }""", "T0304: Duplicate field 'a' in record literal.")
        setup()
        reportedByNew("""let f = { x, x } -> x""", "T0305: Duplicate parameter 'x' in lambda.")
    }

    @Test
    fun `a record update that adds a field`() = reportedByNew(
        """
        let p = { x = 1, y = 2 }
        let q = { ...p, z = 3 }
        """,
        "T0203: Cannot add new field 'z' to record type.",
    )

    @Test
    fun `alternatives that bind different names`() = reportedByNew(
        """
        type T = | A { n: Int }, B { m: Int } |
        let f = { t: T } -> match t is
          A { n } | B { m } -> 1
        """,
        "V0605: Or-pattern alternatives must bind the same variables.",
    )

    @Test
    fun `a record literal that does not have its annotation's fields`() = reportedByNew(
        """
        type Person = { name: Str, age: Int }
        let p: Person = { name = "a" }
        """,
        "T0202: Type annotation mismatch: record is missing field(s) age",
    )

    @Test
    fun `a match that leaves cases out is rejected by the validators, with nothing for the current core to do`() = reportedByNew(
        """
        type Color = | Red, Green, Blue |
        let name = { c: Color } -> match c is
          Red -> "red"
        """,
        "V0601: ",
    )

    @Test
    fun `every fault of a module is reported, each declaration after a faulty one still checked`() {
        val code = """
            let a: Int = "x"
            let b = [1, "y"]
            let c = a
            let d: Str = 5
        """
        reportedByNew(code, "T0210: Type annotation mismatch for 'a'")
        setup()
        assertEquals(3, check(CoreSwitch.Mode.NEW, code).errors.size, "three declarations are at fault, and `c` — which only uses one of them — is not")
    }

    @Test
    fun `a rejected module still has the tree of what did check`() {
        val new = check(
            CoreSwitch.Mode.NEW,
            """
            let good = { x: Int } -> x
            let broken: { x: Int } -> Str = { x } -> x
            """,
        )
        assertEquals(true, new.outcome?.rejected)
        val typed = (new.result as TypeChecker.TypeCheckResult.Failure).typedModule
        assertNotNull(typed, "an editor reads types off it")
        assertTrue(typed.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>().any { it.name == "good" })
    }

    private fun faults(n: Int): String = buildString {
        for (k in 0 until n) append("let a$k: Int = \"x\"\nlet b$k = [1, \"y\", a$k]\n")
    }

    @Test
    fun `reporting a module takes time that grows with its faults, not with their square`() {
        fun time(n: Int): Long = (1..3).minOf {
            setup()
            val t0 = System.nanoTime()
            val told = check(CoreSwitch.Mode.NEW, faults(n))
            val t = System.nanoTime() - t0
            assertEquals(true, told.outcome?.rejected)
            assertEquals(2 * n, told.errors.size)
            t
        }
        time(125)
        val small = time(250)
        val large = time(2000)
        assertTrue(large < small * 24, "500 faults took ${small / 1_000_000} ms, 4000 took ${large / 1_000_000} ms")
        println("CORE-DIAG-SCALING 500 faults ${small / 1_000_000} ms, 4000 faults ${large / 1_000_000} ms")
    }

    @Test
    fun `an impl whose operation fixes the impl's own variable`() = reportedByNew(
        """
        type Box 'a = { v: 'a }
        ability Weight for 'a where { weight: { it: 'a } -> Int }
        impl Weight for Box 'a where { weight = { it } -> it.v }
        """,
        "T0210: Operation 'weight' in ability 'Weight' only works when 'a is Int, but the impl is written for every 'a.",
    )

    @Test
    fun `a fault found by looking and a match that leaves cases out are both reported`() = reportedByNew(
        """
        type Color = | Red, Green, Blue |
        let name = { c: Color } -> match c is
          Red -> "red"
        let n = nope
        """,
        "V0702: Undefined variable or function: nope",
    )

    @Test
    fun `what a block's let was given by an operator is settled there, so a later misuse is reported where it is`() = reportedByNew(
        """
        let help = { a, b } -> a + b
        let main = {} -> do
          let x = help { a = 5, b = 6 }
          "hi ${'$'}(x)"
        """,
        "T0201: String interpolation requires String type, but expression has type Int",
    )

    @Test
    fun `a rejected module says what each expression was asked to be`() {
        val new = check(CoreSwitch.Mode.NEW, """let f : {} -> Result Int Str = {} -> xR""")
        assertEquals(true, new.outcome?.rejected)
        val failure = new.result as TypeChecker.TypeCheckResult.Failure
        assertTrue(failure.expectedTypeAt.values.any { com.mezze.language.ast.prettyPrintType(it) == "Result Int Str" }, "an editor offers `Ok` and `Err` there: ${failure.expectedTypeAt}")
    }

    @Test
    fun `an ability asked of a variable a function's own parameters write is added to its type`() =
        acceptedByNew("""let eq = { a: 'a, b: 'a } -> a == b""")

    @Test
    fun `an interpolation takes a Str in a module's own expression too`() = reportedByNew(
        "\"${'$'}(True)\"",
        "T0201: String interpolation requires String type, but expression has type Bool",
    )

    /** Both cores accept [code], and the new one checks it itself. */
    private fun acceptedByNew(code: String) {
        val old = check(CoreSwitch.Mode.OLD, code)
        setup()
        val new = check(CoreSwitch.Mode.NEW, code)
        assertTrue(old.result is TypeChecker.TypeCheckResult.Success, "the current core accepts it: ${old.errors.map(::shown)}")
        assertTrue(new.result is TypeChecker.TypeCheckResult.Success, "the new core accepts it: ${new.errors.map(::shown)}")
        assertNull(new.outcome?.fallback, "and checks it itself")
    }

    @Test
    fun `a callback that performs fewer effects than its slot allows fits the slot`() = acceptedByNew(
        """
        use std::effects::async::{ Async, LoomAsync, await, map_ok }
        use std::result

        let main = {} -> perform LoomAsync in do
          let p  = Async.spawn { f = {} -> 10 }
          let q  = map_ok { p = p, f = { val } -> val + 5 }
          let r  = await { p = q }
          result::get_or { result = r, def = -1 }
        """,
    )

    @Test
    fun `a parameter handed to an operation that charges its callback carries the callback's row`() = acceptedByNew(
        """
        use std::effects::async::{ Async, LoomAsync, await as await_result, sleep as async_sleep }
        use std::effects::log::{ println, Console }

        let spawn = { f } -> Async.spawn { f = f }

        perform Console in perform LoomAsync in do
          let t = spawn { f = {} -> println { msg = "in the task" } }
          await_result { p = t }
        """,
    )

    @Test
    fun `a fault this core has no wording for yet is the current core's to report`() {
        val new = check(CoreSwitch.Mode.NEW, """let f = { x: Int } -> x.nope {}""")
        assertTrue(new.errors.isNotEmpty())
        assertEquals(false, new.outcome?.rejected, "the current core reported it")
        assertTrue(null in new.currentCoreChecked)
    }

    private val tickAndNoise = """
        effect Tick where { tick: {} -> Int <Tick> }
        impl Tick for Ticker where { tick = {} -> 1 }
        effect Noise where { shout: {} -> Int <Noise> }
        impl Noise for Loud where { shout = {} -> 2 }
    """.trimIndent()

    @Test
    fun `a callback that performs what neither its slot nor the function's closed row names`() = reportedByNew(
        tickAndNoise + """

        let runs: { f: { x: Int } -> Int <Tick, ...> } -> Int <Tick> = { f } -> f { x = 1 }
        let go = {} -> runs { f = { x } -> Noise.shout {} }
        """.trimIndent(),
        "T0210: This callback performs <Noise>, and `runs` calls it without carrying those effects",
    )

    @Test
    fun `a callback handed to a function that only hands it on is not held against that function's row`() = acceptedByNew(
        """
        use std::effects::async::{ Async, promise_from }
        use std::effects::async::atom::{ Atom, reset }

        let p = { a: Atom Int } -> promise_from { setup = { complete, fail, on_cancel } -> do
          on_cancel { hook = { reason } -> do
            reset { atom = a, val = 1 }
            {}
          }
          complete { val = 7 }
        }
        """,
    )

    @Test
    fun `a newtype built as a variant is`() = reportedByNew(
        """
        newtype Point = Int
        let p = Point { val = 1 }
        """,
        "T0212: Newtype 'Point' is not a record. Construct with 'Point.(...)'",
    )

    @Test
    fun `a record type constructed as a newtype is`() = reportedByNew(
        """
        type Handler = { x: Int }
        let h = Handler.(1)
        """,
        "T0212: 'Handler' is a record type, not a newtype.",
    )

    @Test
    fun `a newtype whose constructor its module keeps`() = reportedByNew(
        """
        use std::nat::{ Nat }
        let n = Nat.(3)
        """,
        "M0803: Cannot construct newtype 'Nat'",
    )

    @Test
    fun `a signature may name an associated type its having clause gives`() {
        val code = """
            ability Producer for 'a having 'out where { produce: { it: 'a } -> 'out }
            impl Producer for Int having 'out = Str where { produce = { it } -> "x" }
            pub let ok: { x: 'a } with Producer 'a having 'out = Str -> 'out = { x } -> x.produce {}
            let got = ok { x = 1 }
        """
        acceptedByNew(code)
    }

    @Test
    fun `a having value is not refused for want of an impl in scope`() = acceptedByNew(
        """
        ability Fmt for 'c having 'out where { fmt: { it: 'c } -> 'out }
        pub let f: { c: 'c } with Fmt 'c having 'out = Str -> Str = { c } -> c.fmt {}
        """,
    )

    @Test
    fun `an operation called through a type's name is not an undefined name`() {
        val new = check(CoreSwitch.Mode.NEW, """
            use std::codec::json::{ Json, FromJson, json_default }
            use std::codec::core::{ DecodeError }
            type Point = { x: Int, y: Int }
            let raw: Json = JObject { fields = [] }
            let dec: Result Point DecodeError = Point.from_json { it = raw }
        """)
        assertTrue(new.result is TypeChecker.TypeCheckResult.Success, "accepted: ${new.errors.map(::shown)}")
        assertEquals("an operation called through a type's name", new.outcome?.fallback)
    }

    @Test
    fun `an operator no impl is for`() = reportedByNew(
        """let f = { x: Int } -> x + "a"""",
        "V0402: Cannot use '+' with Str, Int.",
    )

    @Test
    fun `an impl's requirement its argument lacks is reported as the use that chose the impl`() = reportedByNew(
        """
        type Wrapper = { val: Int }
        ability MyEq for 'a where {
            my_eq: {it: 'a, r: 'a} -> Bool
        }
        impl MyEq for ['a] where {
            my_eq: {it: ['a], r: ['a]} with MyEq 'a -> Bool = {r} -> True
        }
        let w1: Wrapper = { val = 1 }
        let test = {} -> [w1].my_eq {r = [w1]}
        """,
        "V0402: [Wrapper] does not implement 'MyEq'.",
    )

    @Test
    fun `a constraint written with types no impl is for`() = reportedByNew(
        """
        ability Weigh for 'a where { weigh: { it: 'a } -> Int }
        type Src = { n: Int }
        impl Weigh for Src where { weigh = { it } -> 1 }
        pub let p: { x: Int } with Weigh Int -> Int = { x } -> 1
        """,
        "V0408: Int does not implement 'Weigh'.",
    )

    private fun sameVerdict(code: String): Boolean {
        val old = check(CoreSwitch.Mode.OLD, code)
        setup()
        val new = check(CoreSwitch.Mode.NEW, code)
        val accepted = old.result is TypeChecker.TypeCheckResult.Success
        assertEquals(accepted, new.result is TypeChecker.TypeCheckResult.Success, "both cores give the same verdict: ${new.errors.map(::shown)}")
        return accepted
    }

    private fun eqAndHashFor(type: String) = """
        use std::abilities::compare::{ Eq, Hash }
        $type
        impl Eq for P where { eq = { it, r } -> True, neq = { it, r } -> False }
        impl Hash for P where { hash: { it: P } -> Int = { it } -> 1 }
    """

    @Test
    fun `a written impl of an ability its receiver derives is a second instance`() =
        assertEquals(false, sameVerdict(eqAndHashFor("type P = { a: Int, b: Str }")))

    @Test
    fun `a written impl for a receiver with a field that has no impl is its only instance`() =
        assertEquals(true, sameVerdict(eqAndHashFor("type P = { a: Int, f: {} -> Int }")))

    @Test
    fun `an ability asked of a record whose fields are still being found is not refused`() = assertEquals(true, sameVerdict(
        """
        type Item = { name: Str, price: Int, qty: Int }
        ability Priced for 'a where { total: { it: 'a } -> Int }
        impl Priced for Item where { total = { it } -> it.price * it.qty }
        let main = {} -> do
          let cart = [{ name = "olive oil", price = 899, qty = 2 }]
          cart.map { f = { x } -> "${'$'}(x.name): ${'$'}(x.total {}.to_str {})" }
        """,
    ))

    @Test
    fun `an impl operation may return a function that performs less than its ability lists`() = acceptedByNew(
        """
        effect Log where { log: {msg: Str} -> {} }
        ability Factory for 'a where { create_logger: {it: 'a, prefix: Str} -> ({msg: Str} -> {} <Log>) }
        impl Factory for Str where { create_logger = {it, prefix} -> {msg} -> {} }
        let mk = {} -> "".create_logger {prefix = "INFO"}
        """,
    )

    @Test
    fun `callbacks in a list's records that share one row each perform what any of them does`() = acceptedByNew(
        """
        use std::effects::async::{ Async, LoomAsync, await, select }
        use std::result

        let pick = { pa: Promise Int, pb: Promise Int } -> select { branches = [
          { when = {} -> pa.is_done {}, run = {} -> result::get_or { result = await { p = pa }, def = -1 } },
          { when = {} -> pb.is_done {}, run = {} -> result::get_or { result = await { p = pb }, def = -1 } },
        ] }
        """,
    )

    @Test
    fun `a module's own match whose arms differ in type is refused, as in a let`() {
        // Same rules throughout: the new core refuses it as it refuses the same match in a `let`.
        // The current core still lets it pass there (its top-level solve keeps only some faults).
        val new = check(CoreSwitch.Mode.NEW, """
            let o = Some { val = 1 }
            match o is
              Some { val = n } -> n
              None -> "none"
        """)
        assertNull(new.outcome?.fallback, "the module does not fall back")
        assertEquals(true, new.outcome?.rejected, "the new core rejected the module itself")
        assertTrue(new.errors.first().code.name.startsWith("T0201"), "T0201: ${new.errors.map(::shown)}")
    }

    @Test
    fun `an annotation's variable the body makes a type`() = reportedByNew(
        """
        let f: { x: 'a } -> 'a = { x } -> 42
        f { x = 3 }
        """,
        "T0210: Type annotation mismatch for 'f': Annotation declares type variable ''a' but implementation forces it to concrete type 'Int'",
    )

    @Test
    fun `two of an annotation's variables the body makes one`() = reportedByNew(
        """
        let f: { a: 'a, b: 'b } -> 'a = { a, b } -> b
        f { a = 1, b = 2 }
        """,
        "T0210: Type annotation mismatch for 'f': Annotation declares distinct type variables 'a' and 'b'",
    )

    @Test
    fun `an ability impl's operation that returns the wrong type`() = reportedByNew(
        """
        ability Show for 'a where {
          show: {it: 'a} -> Str
        }

        impl Show for Int where {
          show = {it} -> it
        }

        let display = {value} -> value.show {}

        display {value = 42}
        """,
        "T0201: Type error in ability 'Show' operation 'show' implementation: Type mismatch: expected Str, but got Int",
    )

    @Test
    fun `a performer's operation that returns the wrong type`() = reportedByNew(
        """
        effect State having 'state where {
            get: {} -> 'state <State>
        }

        impl State for BadCounter having 'state = Int where {
            get = {} -> "not an int"
        }
        """,
        "T0201: Type error in impl 'BadCounter' operation 'get': Type mismatch: expected Int, but got Str",
    )

    @Test
    fun `a performer whose binding is not what the body it handles requires`() = reportedByNew(
        """
        effect Store having 'val where { get: {} -> 'val <Store> }
        impl Store for IntStore having 'val = Int where { get = {} -> 1 }
        impl Store for StrStore having 'val = Str where { get = {} -> "A STRING" }
        pub let as_int: {} -> Int <Store> = {} -> Store.get {}
        pub let bad: {} -> Int <*> = {} -> perform StrStore in as_int {}
        pub let main = {} -> {}
        """,
        "T0201: Handler type mismatch: performer 'StrStore' binds `having 'val` to Str",
    )

    @Test
    fun `a condition that is not a Bool`() = reportedByNew(
        """
        let fail5 = {x} -> if "not a bool" then Dog else Cat
        """,
        "V0704: Cannot use constructor 'True' on non-variant type: Str",
    )

    @Test
    fun `a constructor pattern on a value that is no variant`() = reportedByNew(
        """
        let getValue: {x: Int} -> Int = {x} -> x * 2

        let test = {x: Int} ->
            match x is
                _ if let Some {val = v} = getValue {x = 5} -> v
                _ -> 0
        """,
        "V0704: Cannot use constructor 'Some' on non-variant type: Int",
    )

    @Test
    fun `a newtype's function given an effect its payload does not declare`() = reportedByNew(
        """
        use std::int
        effect Tick where { tick: {} -> Int <Tick> }
        impl Tick for Ticker where { tick = {} -> 1 }
        newtype Thunk = {} -> Int
        pub let x: {} -> Int = {} -> match Thunk.({} -> Tick.tick {}) is
          Thunk.(f) -> f {}
        pub let main = {} -> {}
        """,
        "T0201: Effect row mismatch: declared effects <Tick> but actual performs only <>",
    )

    @Test
    fun `a field of a record argument whose type is not what the parameter's is`() = reportedByNew(
        """
        let pick = { a: 'a, b: 'a } -> a
        let n = pick { a = 1, b = "two" }
        """,
        "T0201: Type mismatch for argument",
    )

    @Test
    fun `a name nothing defines in an ability impl's operation`() = reportedByNew(
        """
        ability Process for 'a where {
          process: {it: 'a} -> Str
        }

        impl Process for Int where {
          process = {it} -> undefinedFunction {x = it}
        }

        let p = {x} -> x.process {}

        p {x = 5}
        """,
        "V0702: Type error in ability 'Process' operation 'process' implementation: Undefined variable 'undefinedFunction'",
    )

    @Test
    fun `a name nothing defines in a performer's operation`() = reportedByNew(
        """
        effect Beep where { beep: {} -> Int <Beep> }
        impl Beep for Beeper where { beep = {} -> nonexistent_thing }
        """,
        "V0702: Type error in impl 'Beeper' operation 'beep' implementation: Undefined variable 'nonexistent_thing'",
    )

    @Test
    fun `an operation called on an ability or effect nothing defines`() = reportedByNew(
        """
        let x = UnknownEffect.operation {arg = 42}
        """,
        "V0702: 'UnknownEffect' is not defined. Cannot access method 'operation' on undefined ability or effect.",
    )

    @Test
    fun `an inherent operation that names a receiver it does not take`() = reportedByNew(
        """
        type Box = { v: Int }
        impl Box where {
          get = {} -> it.v,
        }
        pub let main = {} -> do
          let b = { v = 21 }
          b.get {}
        """,
        "V0702: Type error in inherent impl operation 'get' implementation: Undefined variable 'it'.",
    )

    @Test
    fun `a closed record pattern that leaves fields out`() = reportedByNew(
        """
        let record = { x = 1, y = 2, z = 3 }
        let { x, y } = record
        """,
        "V0602: Non-exhaustive record pattern: missing field z.",
    )

    @Test
    fun `a constructor built with a field its payload does not have`() = reportedByNew(
        """
        type Box = | Boxed { a: Int } |
        let x = Boxed { a = 1, b = 2 }
        """,
        "T0204: Variant constructor Boxed expects exact fields a but got extra field(s): b",
    )

    /** A declaration's own fault is reported before what a later one makes of it: the handler is dead only because `f`'s annotation drops its row. */
    @Test
    fun `a refused annotation comes before the handler it leaves with nothing to do`() {
        val code = """
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for Ticker where { tick = {} -> 7 }
            type Box = { v: Int }
            let f: {} -> Box = {} -> { v = Tick.tick {} }
            perform Ticker in do
              let b = f {}
              b.v
        """
        val old = check(CoreSwitch.Mode.OLD, code)
        setup()
        val new = check(CoreSwitch.Mode.NEW, code)
        assertNull(new.outcome?.fallback, "the module does not fall back")
        assertEquals(shown(old.errors.first()), shown(new.errors.first()))
        assertTrue(new.errors.first().message.contains("performs effect <Tick>"), new.errors.first().message)
    }
}
