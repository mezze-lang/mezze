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
 * A rejected program is reported by inference itself, each diagnostic with its
 * code, place, message and hints — never as a module it could not check.
 */
class CoreDiagnosticsTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    /** How a module's check went: [internalFailure] is what the compiler said of itself, where the check failed inside it rather than on the program. */
    private class Outcome(val internalFailure: String?, val rejected: Boolean)

    private class Told(val errors: List<TypeChecker.TypeCheckError>, val outcome: Outcome, val result: TypeChecker.TypeCheckResult)

    private fun check(code: String): Told {
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))
        val errors = (result as? TypeChecker.TypeCheckResult.Failure)?.errors.orEmpty()
        val unhandled = errors.firstOrNull { it.code == com.mezze.language.parsedast.diagnostics.ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE }
        return Told(errors, Outcome(unhandled?.message, errors.isNotEmpty() && unhandled == null), result)
    }

    private fun shown(e: TypeChecker.TypeCheckError) = "${e.code} @${e.loc?.startLine}:${e.loc?.startCol}-${e.loc?.endLine}:${e.loc?.endCol} ${e.message} ${e.hints} ${e.fixHints}"

    /** [code] is rejected, its first diagnostic [first], and inference words it itself. */
    private fun reported(code: String, first: String) {
        val told = check(code)
        assertTrue(told.errors.isNotEmpty(), "the program is rejected")
        assertNull(told.outcome.internalFailure, "inference checks the module")
        assertTrue(told.errors.first().let { "${it.code.name.substringBefore('_')}: ${it.message}" }.startsWith(first), "reported as: ${told.errors.first().code} ${told.errors.first().message}")
    }

    @Test
    fun `an element of another type`() = reported(
        """let xs = [1, "two", 3]""",
        "T0201: Seq element at index 1 has type Str but seq expects Int",
    )

    @Test
    fun `a value that is not what its annotation says`() = reported(
        """
        let n: Int = "five"
        """,
        "T0210: Type annotation mismatch for 'n': declared as Int but expression has type Str",
    )

    @Test
    fun `a function whose body is not what its annotation returns`() = reported(
        """
        let size: { s: Str } -> Int = { s } -> s
        """,
        "T0210: Type annotation mismatch for 'size': declared as { s: Str } -> Int but expression has type { s: Str } -> Str",
    )

    @Test
    fun `an argument of the wrong type`() = reported(
        """
        let add = { x: Int, y: Int } -> x
        let n = add { x = 1, y = "two" }
        """,
        "T0201: `y` must be Int, but this is Str",
    )

    @Test
    fun `an argument the function does not take`() = reported(
        """
        let add = { x: Int, y: Int } -> x
        let n = add { x = 1, y = 2, z = 3 }
        """,
        "T0203: `add` does not take `z`",
    )

    @Test
    fun `a name nothing defines, with what it may have been meant as`() = reported(
        """
        let total = 1
        let n = totl
        """,
        "V0702: Undefined variable or function: totl. Did you mean: total",
    )

    @Test
    fun `an interpolated value that is not a string`() = reported(
        """
        let n = 5
        let s = "n is ${'$'}(n)"
        """,
        "T0201: String interpolation requires String type, but expression has type Int",
    )

    @Test
    fun `branches of different types`() = reported(
        """
        let pick = { b: Bool } -> if b then 1 else "one"
        """,
        "T0201: the `else` branch is Str, but the `then` branch is Int",
    )

    @Test
    fun `a local annotation its value does not meet`() = reported(
        """
        let f = {} -> do
          let n: Int = "five"
          n
        """,
        "T0201: Type annotation mismatch for 'let binding in do block': declared as Int but expression has type Str",
    )

    @Test
    fun `an operator no impl is for, in a module with another fault`() = reported(
        """
        let a: Int = "x"
        let n = 1 + "two"
        """,
        "T0210: Type annotation mismatch for 'a'",
    )

    /**
     * `1 + 2` is Int, by `NumAdd`'s `'out`: against a Str annotation it is the annotation's mismatch, as `let s: Str = 3`
     * is — not "Type mismatch for associated type 'out': expected Int but got Str", which blamed the impl for a type the
     * program's annotation asked for.
     */
    @Test
    fun `an operator's result used as another type is the annotation's mismatch`() = reported(
        """
        let s: Str = 1 + 2
        """,
        "T0210: Type annotation mismatch for 's': declared as Str but expression has type Int",
    )

    @Test
    fun `a field given twice, a parameter named twice`() {
        reported("""let r = { a = 1, a = 2 }""", "T0304: Duplicate field 'a' in record literal.")
        setup()
        reported("""let f = { x, x } -> x""", "T0305: Duplicate parameter 'x' in lambda.")
    }

    @Test
    fun `a record update that adds a field`() = reported(
        """
        let p = { x = 1, y = 2 }
        let q = { ...p, z = 3 }
        """,
        "T0203: Cannot add new field 'z' to record type.",
    )

    @Test
    fun `alternatives that bind different names`() = reported(
        """
        type T = | A { n: Int }, B { m: Int } |
        let f = { t: T } -> match t is
          A { n } | B { m } -> 1
        """,
        "V0605: Or-pattern alternatives must bind the same variables.",
    )

    @Test
    fun `a record literal that does not have its annotation's fields`() = reported(
        """
        type Person = { name: Str, age: Int }
        let p: Person = { name = "a" }
        """,
        "T0202: Type annotation mismatch: record is missing field(s) age",
    )

    @Test
    fun `a match that leaves cases out is rejected by the validators`() = reported(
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
        reported(code, "T0210: Type annotation mismatch for 'a'")
        setup()
        assertEquals(3, check(code).errors.size, "three declarations are at fault, and `c` — which only uses one of them — is not")
    }

    @Test
    fun `a rejected module still has the tree of what did check`() {
        val new = check(
            """
            let good = { x: Int } -> x
            let broken: { x: Int } -> Str = { x } -> x
            """,
        )
        assertEquals(true, new.outcome.rejected)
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
            val told = check(faults(n))
            val t = System.nanoTime() - t0
            assertEquals(true, told.outcome.rejected)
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
    fun `an impl whose operation fixes the impl's own variable`() = reported(
        """
        type Box 'a = { v: 'a }
        ability Weight for 'a where { weight: { it: 'a } -> Int }
        impl Weight for Box 'a where { weight = { it } -> it.v }
        """,
        "T0210: Operation 'weight' in ability 'Weight' only works when 'a is Int, but the impl is written for every 'a.",
    )

    @Test
    fun `a fault found by looking and a match that leaves cases out are both reported`() = reported(
        """
        type Color = | Red, Green, Blue |
        let name = { c: Color } -> match c is
          Red -> "red"
        let n = nope
        """,
        "V0702: Undefined variable or function: nope",
    )

    @Test
    fun `what a block's let was given by an operator is settled there, so a later misuse is reported where it is`() = reported(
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
        val new = check("""let f : {} -> Result Int Str = {} -> xR""")
        assertEquals(true, new.outcome.rejected)
        val failure = new.result as TypeChecker.TypeCheckResult.Failure
        assertTrue(failure.expectedTypeAt.values.any { com.mezze.language.ast.prettyPrintType(it) == "Result Int Str" }, "an editor offers `Ok` and `Err` there: ${failure.expectedTypeAt}")
    }

    @Test
    fun `an ability asked of a variable a function's own parameters write is added to its type`() =
        accepted("""let eq = { a: 'a, b: 'a } -> a == b""")

    @Test
    fun `an interpolation takes a Str in a module's own expression too`() = reported(
        "\"${'$'}(True)\"",
        "T0201: String interpolation requires String type, but expression has type Bool",
    )

    /** [code] is accepted. */
    private fun accepted(code: String) {
        val told = check(code)
        assertTrue(told.result is TypeChecker.TypeCheckResult.Success, "accepted: ${told.errors.map(::shown)}")
    }

    @Test
    fun `a callback that performs fewer effects than its slot allows fits the slot`() = accepted(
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
    fun `a parameter handed to an operation that charges its callback carries the callback's row`() = accepted(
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
    fun `a field read off a primitive is reported as that`() {
        val told = check("""let f = { x: Int } -> x.nope""")
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0205_FIELD_NOT_FOUND, told.errors.first().code, told.errors.map(::shown).toString())
        assertEquals(true, told.outcome.rejected)
    }

    private val tickAndNoise = """
        effect Tick where { tick: {} -> Int <Tick> }
        impl Tick for Ticker where { tick = {} -> 1 }
        effect Noise where { shout: {} -> Int <Noise> }
        impl Noise for Loud where { shout = {} -> 2 }
    """.trimIndent()

    @Test
    fun `a callback that performs what neither its slot nor the function's closed row names`() = reported(
        tickAndNoise + """

        let runs: { f: { x: Int } -> Int <Tick, ...> } -> Int <Tick> = { f } -> f { x = 1 }
        let go = {} -> runs { f = { x } -> Noise.shout {} }
        """.trimIndent(),
        "T0210: This callback performs <Noise>, and `runs` calls it without carrying those effects",
    )

    @Test
    fun `a callback handed to a function that only hands it on is not held against that function's row`() = accepted(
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
    fun `a newtype built as a variant is`() = reported(
        """
        newtype Point = Int
        let p = Point { val = 1 }
        """,
        "T0212: Newtype 'Point' is not a record. Construct with 'Point.(...)'",
    )

    @Test
    fun `a record type constructed as a newtype is`() = reported(
        """
        type Handler = { x: Int }
        let h = Handler.(1)
        """,
        "T0212: 'Handler' is a record type, not a newtype.",
    )

    @Test
    fun `a newtype whose constructor its module keeps`() = reported(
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
        accepted(code)
    }

    @Test
    fun `a having value is not refused for want of an impl in scope`() = accepted(
        """
        ability Fmt for 'c having 'out where { fmt: { it: 'c } -> 'out }
        pub let f: { c: 'c } with Fmt 'c having 'out = Str -> Str = { c } -> c.fmt {}
        """,
    )

    @Test
    fun `an operation called through a type's name is not an undefined name`() {
        val new = check("""
            use std::codec::json::{ Json, FromJson, json_default }
            use std::codec::core::{ DecodeError }
            type Point = { x: Int, y: Int }
            let raw: Json = JObject { fields = [] }
            let dec: Result Point DecodeError = Point.from_json { it = raw }
        """)
        assertTrue(new.result is TypeChecker.TypeCheckResult.Success, "accepted: ${new.errors.map(::shown)}")
        assertNull(new.outcome.internalFailure, "the operation is the method call it stands for")
    }

    @Test
    fun `an operator no impl is for`() = reported(
        """let f = { x: Int } -> x + "a"""",
        "V0402: Cannot use '+' on Int and Str: `Int + …` takes Float, Int or Nat on the right, and the right side is Str.",
    )

    // ---- operators: worded as the operator written, once, at the side at fault ----
    // `a + b` is checked as `a.add { r = b }`. Each of these was worded from that: a field `r` nobody wrote, the
    // ability's arguments in declaration order (right side first), an impl to write for a builtin, a fault twice.

    /** [code] is rejected with exactly one diagnostic, shown as `CODE @line:col-line:col message`. */
    private fun once(code: String): String {
        val told = check(code)
        assertNull(told.outcome.internalFailure, "inference checks the module")
        assertEquals(1, told.errors.size, "one diagnostic: ${told.errors.map(::shown)}")
        val e = told.errors.single()
        return "${e.code.name.substringBefore('_')} @${e.loc?.startLine}:${e.loc?.startCol}-${e.loc?.endLine}:${e.loc?.endCol} ${e.message}"
    }

    private fun hintsOf(code: String): List<String> = check(code).errors.single().hints

    @Test
    fun `an equality between two types is reported at the right side, as the operator`() = assertEquals(
        "T0201 @1:14-1:16 Cannot use '==' on Int and Str: both sides must be the same type, and the left side is Int but the right side is Str.",
        once("""let y = 1 == "1""""),
    )

    @Test
    fun `an ordering between two types names no field r`() = assertEquals(
        "T0201 @1:13-1:15 Cannot use '<' on Int and Str: both sides must be the same type, and the left side is Int but the right side is Str.",
        once("""let y = 1 < "a""""),
    )

    @Test
    fun `a logical operator on a non-Bool left side is one fault, at the left side`() = assertEquals(
        "V0402 @1:9-1:9 Cannot use '&&' on Int: `&&` works on Bool, and the left side is Int.",
        once("let y = 5 && True"),
    )

    @Test
    fun `a logical operator on a non-Bool right side is reported at the right side`() = assertEquals(
        "T0201 @1:17-1:17 Cannot use '||' on Bool and Int: `||` works on Bool, and the right side is Int.",
        once("let y = True || 3"),
    )

    @Test
    fun `an addition the left side's impls do not take names the sides in the order written`() {
        val code = "let x = 1\nlet y = x + \"a\""
        assertEquals(
            "V0402 @2:13-2:15 Cannot use '+' on Int and Str: `Int + …` takes Float, Int or Nat on the right, and the right side is Str.",
            once(code),
        )
        // How text is joined, not an impl to write for a builtin, nor a list of every impl.
        assertEquals(1, hintsOf(code).size, hintsOf(code).toString())
        assertTrue(hintsOf(code).single().startsWith("`+` does not join text"), hintsOf(code).toString())
    }

    @Test
    fun `an addition on a left side nothing adds is reported at the left side, with the types it works on`() = assertEquals(
        "V0402 @1:9-1:11 Cannot use '+' on Str: `+` works on Float, Frac, Int and Nat, and the left side is Str.",
        once("""let y = "a" + 1"""),
    )

    @Test
    fun `an addition on an Option says to take the value out`() {
        val code = "let y = Some { val = 1 } + 1"
        assertEquals(
            "V0402 @1:9-1:24 Cannot use '+' on Option Int: `+` works on Float, Frac, Int and Nat, and the left side is Option Int.",
            once(code),
        )
        assertTrue(hintsOf(code).single().startsWith("the left side is an Option, not the value inside it"), hintsOf(code).toString())
    }

    @Test
    fun `an operator on a type the module declares offers the impl to write`() {
        val code = "type Money = { c: Int }\nlet m: Money = { c = 1 }\nlet y = m + m"
        assertEquals(
            "V0402 @3:9-3:9 Cannot use '+' on Money: `+` works on Float, Frac, Int and Nat, and the left side is Money.",
            once(code),
        )
        assertEquals(listOf("to give Money a `+`, write `impl NumAdd Money for Money having 'out = … where { … }`"), hintsOf(code))
    }

    @Test
    fun `an operator a generic function uses is reported at the argument that reaches it`() = assertEquals(
        // The headline is the operator's; where `a` is used, and what `+` works on, are the frame's labels (CLI snapshot v0402-*).
        "V0402 @2:17-2:19 Cannot use '+' on Str",
        once("let f = { a: 'a } -> a + 1\nlet y = f { a = \"s\" }"),
    )

    @Test
    fun `an operator through a call labels where the value is made and where the operator uses it, and fixes text with a parse`() {
        val e = check(
            "let price = { qty } -> do\n  let unit = 3\n  unit * qty\npub let main = {} -> do\n  let n = \"4\"\n  let total = price { qty = n }\n  total",
        ).errors.single()
        assertEquals("Cannot use '*' on Int and Str", e.message)
        assertEquals(
            listOf(
                "6:29-6:29 primary `price` uses `qty` with `*`",
                "5:11-5:13 secondary `n` is Str here",
                "3:3-3:12 secondary here `Int * …` takes Float, Int or Nat on the right",
            ),
            e.labels.map { "${it.loc.startLine}:${it.loc.startCol}-${it.loc.endLine}:${it.loc.endCol} ${if (it.primary) "primary" else "secondary"} ${it.message}" },
        )
        val fix = e.fixHints.single() as com.mezze.language.parsedast.diagnostics.FixHint.Suggestion
        assertEquals(listOf("int::from_str { s = n }.get_or { def = 0 }", "use std::int\n"), fix.edits.map { it.newText })
    }

    @Test
    fun `an operator over two lines is reported at the side at fault`() = assertEquals(
        "V0402 @3:3-3:5 Cannot use '+' on Int and Str: `Int + …` takes Float, Int or Nat on the right, and the right side is Str.",
        once("let a = 1\nlet y = a +\n  \"x\""),
    )

    @Test
    fun `the impl offered for an ability over two types is for the receiver`() = reported(
        // The ability's arguments come right side first (`Mix 'r for 'l` is `[r, l]`); the impl was offered for the right side.
        """
        ability Mix 'r for 'l where { mix: { it: 'l, r: 'r } -> Int }
        impl Mix Int for Int where { mix = { it, r } -> it }
        let y = "s".mix { r = 1 }
        """,
        "V0402: Int, Str does not implement 'Mix'. To enable this, implement: impl Mix Int for Str where { ... }",
    )

    @Test
    fun `an if condition that is not a Bool is one fault, at the condition`() = assertEquals(
        "T0201 @1:12-1:12 The `if` condition must be Bool, but this is Int.",
        once("let y = if 5 then 1 else 2"),
    )

    @Test
    fun `an impl's requirement its argument lacks is reported as the use that chose the impl`() = reported(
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
    fun `a constraint written with types no impl is for`() = reported(
        """
        ability Weigh for 'a where { weigh: { it: 'a } -> Int }
        type Src = { n: Int }
        impl Weigh for Src where { weigh = { it } -> 1 }
        pub let p: { x: Int } with Weigh Int -> Int = { x } -> 1
        """,
        "V0408: Int does not implement 'Weigh'.",
    )

    private fun sameVerdict(code: String): Boolean {
        val told = check(code)
        assertNull(told.outcome.internalFailure, "inference checks the module")
        return told.result is TypeChecker.TypeCheckResult.Success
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
    fun `an impl operation may return a function that performs less than its ability lists`() = accepted(
        """
        effect Log where { log: {msg: Str} -> {} }
        ability Factory for 'a where { create_logger: {it: 'a, prefix: Str} -> ({msg: Str} -> {} <Log>) }
        impl Factory for Str where { create_logger = {it, prefix} -> {msg} -> {} }
        let mk = {} -> "".create_logger {prefix = "INFO"}
        """,
    )

    @Test
    fun `callbacks in a list's records that share one row each perform what any of them does`() = accepted(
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
        // Same rules throughout: inference refuses it as it refuses the same match in a `let`.
        val new = check("""
            let o = Some { val = 1 }
            match o is
              Some { val = n } -> n
              None -> "none"
        """)
        assertNull(new.outcome.internalFailure, "the module does not fall back")
        assertEquals(true, new.outcome.rejected, "the module is rejected")
        assertTrue(new.errors.first().code.name.startsWith("T0201"), "T0201: ${new.errors.map(::shown)}")
    }

    @Test
    fun `an annotation's variable the body makes a type`() = reported(
        """
        let f: { x: 'a } -> 'a = { x } -> 42
        f { x = 3 }
        """,
        "T0210: Type annotation mismatch for 'f': Annotation declares type variable ''a' but implementation forces it to concrete type 'Int'",
    )

    @Test
    fun `two of an annotation's variables the body makes one`() = reported(
        """
        let f: { a: 'a, b: 'b } -> 'a = { a, b } -> b
        f { a = 1, b = 2 }
        """,
        "T0210: Type annotation mismatch for 'f': Annotation declares distinct type variables 'a' and 'b'",
    )

    @Test
    fun `an ability impl's operation that returns the wrong type`() = reported(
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
        "T0201: `show` must return Str (ability `Show` declares it), but this returns Int",
    )

    @Test
    fun `a performer's operation that returns the wrong type`() = reported(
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
    fun `a performer whose binding is not what the body it handles requires`() = reported(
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
    fun `a condition that is not a Bool`() = reported(
        """
        let fail5 = {x} -> if "not a bool" then Dog else Cat
        """,
        "T0201: The `if` condition must be Bool, but this is Str.",
    )

    @Test
    fun `a constructor pattern on a value that is no variant`() = reported(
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
    fun `a newtype's function given an effect its payload does not declare`() = reported(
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
    fun `a field of a record argument whose type is not what the parameter's is`() = reported(
        """
        let pick = { a: 'a, b: 'a } -> a
        let n = pick { a = 1, b = "two" }
        """,
        "T0201: `b` must have the same type as `a` (Int), but this is Str",
    )

    @Test
    fun `a name nothing defines in an ability impl's operation`() = reported(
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
    fun `a name nothing defines in a performer's operation`() = reported(
        """
        effect Beep where { beep: {} -> Int <Beep> }
        impl Beep for Beeper where { beep = {} -> nonexistent_thing }
        """,
        "V0702: Type error in impl 'Beeper' operation 'beep' implementation: Undefined variable 'nonexistent_thing'",
    )

    @Test
    fun `an operation called on an ability or effect nothing defines`() = reported(
        """
        let x = UnknownEffect.operation {arg = 42}
        """,
        "V0702: 'UnknownEffect' is not defined. Cannot access method 'operation' on undefined ability or effect.",
    )

    @Test
    fun `an inherent operation that names a receiver it does not take`() = reported(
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
    fun `a closed record pattern that leaves fields out`() = reported(
        """
        let record = { x = 1, y = 2, z = 3 }
        let { x, y } = record
        """,
        "V0602: Non-exhaustive record pattern: missing field `z`.",
    )

    @Test
    fun `a constructor built with a field its payload does not have`() = reported(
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
        val new = check(code)
        assertNull(new.outcome.internalFailure, "inference checks the module")
        assertTrue(new.errors.first().message.contains("performs effect <Tick>"), new.errors.first().message)
    }

    // ── Behaviour the deleted old-core unit tests guarded, checked through inference itself ──

    /** Was ConstraintSimplifierTest's "keeps the first occurrence (earliest loc) for diagnostics". */
    @Test
    fun `the same fault at two sites is reported first where it comes first`() {
        val told = check(
            """
            let f = {x: Int} -> x
            let a = f { x = "s" }
            let b = f { x = "t" }
            """,
        )
        assertTrue(told.errors.isNotEmpty(), "the program is rejected")
        assertNull(told.outcome.internalFailure, "inference checks the module")
        assertEquals(2, told.errors.first().loc?.startLine, "first reported: ${told.errors.map(::shown)}")
    }

    /** Was InvariantCheckerTest's occurs-check: a variable bound to a type containing itself is refused, never kept. */
    @Test
    fun `a type that would have to contain itself is refused as an infinite type`() {
        val told = check(
            """
            let f = {x} -> x { x = x }
            """,
        )
        assertTrue(told.errors.isNotEmpty(), "the program is rejected")
        assertNull(told.outcome.internalFailure, "inference checks the module")
        // Named as what it is — the variable that would contain itself — not as a mismatch between two sides.
        val first = told.errors.first()
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0207_INFINITE_TYPE, first.code, shown(first))
        assertTrue(first.message.startsWith("Infinite type: 'a would have to be { x: 'a } -> ") && first.message.contains("which contains 'a itself"), shown(first))
    }

    /**
     * A recursive structure built from constructors no `type` declares: the function passes itself a part of what it was given,
     * so its parameter's type would contain itself. Was "Type mismatch: expected | Leaf, Node { left: 'a, val: 'b } |, but got 'a"
     * over the whole declaration (two fields), and T0214 "too complex" with no place at all (three fields, two recursive calls).
     */
    @Test
    fun `a recursive structural variant with no declared type is an infinite type where the function calls itself`() {
        val two = check(
            """
            let insert = { tree, v } -> match tree is
              Leaf -> Node { left = Leaf, val = v }
              Node { left, val } -> Node { left = insert { tree = left, v }, val }
            """,
        )
        val three = check(
            """
            let insert = { tree, v } -> match tree is
              Leaf -> Node { left = Leaf, val = v, right = Leaf }
              Node { left, val, right } ->
                if v < val then Node { left = insert { tree = left, v }, val, right }
                else Node { left, val, right = insert { tree = right, v } }
            """,
        )
        for ((told, line) in listOf(two to 3, three to 4)) {
            assertNull(told.outcome.internalFailure, "inference checks the module")
            assertEquals(1, told.errors.size, told.errors.joinToString { shown(it) })
            val e = told.errors.single()
            assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0207_INFINITE_TYPE, e.code, shown(e))
            assertEquals(
                "Infinite type: `insert` calls itself with `tree = left`, and the type of `left` is part of the type of `tree`, " +
                    "so `tree`'s type would have to contain itself",
                e.message, shown(e),
            )
            assertEquals(line, e.loc?.startLine, shown(e))
            assertTrue(e.hints.single().contains("`type Tree 'a = | Leaf, Node { left: Tree 'a, … } |`"), shown(e))
        }
    }

    /** Was SubstitutionClobberGateTest's invariant: two answers for one variable that disagree are a type error, never one of them kept. */
    @Test
    fun `two answers for one variable that disagree are refused, not one kept`() {
        val told = check(
            """
            let f = {x} -> do
              let a: Int = x
              let b: Str = x
              a
            """,
        )
        assertTrue(told.errors.isNotEmpty(), "a variable that is Int and Str at once must be refused")
        assertNull(told.outcome.internalFailure, "inference checks the module")
        val first = told.errors.first()
        assertEquals(3, first.loc?.startLine, shown(first))
        assertTrue(first.message.contains("declared as Str but expression has type Int"), shown(first))
    }
}
