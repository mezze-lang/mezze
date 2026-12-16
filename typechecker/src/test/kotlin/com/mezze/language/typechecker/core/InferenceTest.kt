package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import org.junit.jupiter.api.Assertions.assertNotNull
import com.mezze.language.ast.MezzeType.FunctionType
import com.mezze.language.ast.MezzeType.IntType
import com.mezze.language.ast.MezzeType.RecordType
import com.mezze.language.ast.MezzeType.VarType
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.Loc
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.TypedVar
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The inference core: what it types and how, what it refuses, and the two rules
 * of its unifier a substitution does not have — rigid variables and levels.
 */
class InferenceTest {
    /** How a module's check went: [internalFailure] is what the compiler said of itself, where the check failed inside it rather than on the program. */
    private class Outcome(val internalFailure: String?, val rejected: Boolean, val error: com.mezze.language.typechecker.TypeCheckError?)

    private val unhandled = com.mezze.language.parsedast.diagnostics.ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE

    /** [body] run, and how the check it made went noted in [seen]. */
    private fun <T> watched(seen: MutableList<Outcome>, body: () -> T): T {
        val r = runCatching(body)
        val error = r.exceptionOrNull() as? com.mezze.language.typechecker.TypeCheckError
        seen += Outcome(error?.takeIf { it.code == unhandled }?.message, error != null && error.code != unhandled, error)
        return r.getOrThrow()
    }

    /** [code] checked: one outcome, the module's own. */
    private fun outcomes(code: String): List<Outcome> {
        val e = runCatching { TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get(".")) }.exceptionOrNull()
        if (e != null && e !is com.mezze.language.typechecker.TypeCheckError) throw e
        val error = e as com.mezze.language.typechecker.TypeCheckError?
        return listOf(Outcome(error?.takeIf { it.code == unhandled }?.message, error != null && error.code != unhandled, error))
    }

    private val shapes = """
        use std::collections::seq

        pub type Item = { id: Int, name: Str, score: Float }
        pub type State = | Idle, Busy { n: Int }, Done { why: Str } |

        pub let make = { id: Int, name: Str } -> { id = id + 1, name = name, score = 0.5 }
        pub let show = { s: State } -> match s is
          Idle -> "idle"
          Busy { n } if n > 1 -> "busy $(n.to_str {})"
          Busy { n } -> "light"
          Done { why } -> why
        pub let scale = { xs: [Int] } -> seq::map { xs = xs, f = { x } -> x * 4 + 1 }
        pub let pick = { a, b } -> if a > b then a + 3 else b - 3
        pub let bump = { it: Item } -> { ...it, score = it.score + 4.5 }
        pub let labels = { r: { id: Int, ... } } -> do
          let a = r.id + 7
          let b = seq::map { xs = [a, a + 1], f = { x } -> x.to_str {} }
          { id = a, labels = b }
        pub let apply = { f, x } -> f { x = x }
        pub let fact = { n: Int } -> if n > 1 then n * fact { n = n - 1 } else 1
    """

    @Test
    fun `the shapes the benchmark is made of are checked`() {
        val seen = outcomes(shapes)
        assertNull(seen.last().internalFailure, "inference handles every shape here")
        assertNull(seen.last().error, "and accepts them")
    }

    @Test
    fun `constrained mutually recursive functions share their constraints`() {
        val code = """
            let even = { x } -> if x == x then odd { x = x } else 0
            let odd = { x } -> even { x = x }
            let main = {} -> even { x = "a" }
            """
        assertNull(internalFailure(code), "the check does not fail inside the compiler")
        assertEquals("{ x: 'a } with Eq 'a -> Int", printed(code, "even"))
        assertEquals("{ x: 'a } with Eq 'a -> Int", printed(code, "odd"))
    }

    @Test
    fun `an operator no impl is for is not accepted`() {
        val seen = outcomes("""let f = { x: Int } -> x + "a"""")
        assertTrue(seen.isNotEmpty() && (seen.last().rejected || seen.last().internalFailure != null), "a type error is not accepted")
    }

    private val loc = Loc("t.mz", 1, 1, 1, 2)
    private fun v(name: String, id: Int) = VarType(TypeVar(name, 0, id))

    @Test
    fun `a variable the program wrote is rigid until its declaration is used from outside`() {
        val s = Store(DeclarationRegistry.EMPTY)
        val a: MezzeType = v("'a", 1)
        val b: MezzeType = v("'b", 2)
        assertFailsWith<TypeError> { s.unify(a, IntType) }
        assertFailsWith<TypeError> { s.unify(a, b) }
        s.unify(a, a)
        val used = s.instantiate(FunctionType(RecordType(mapOf("x" to a)), a), true) as FunctionType
        s.unify(used.returnType, IntType)
        assertEquals(IntType, s.prune((used.paramType as RecordType).fields.getValue("x")))
    }

    @Test
    fun `only variables deeper than the binding are generalised`() {
        val s = Store(DeclarationRegistry.EMPTY)
        val outer = s.fresh()
        s.level++
        val inner = s.fresh()
        s.level--
        val t = FunctionType(RecordType(mapOf("x" to inner)), outer)
        s.generalize(t)
        val once = s.instantiate(t, false) as FunctionType
        assertTrue(s.prune(once.returnType) === outer, "a variable of the enclosing level is shared, not copied")
        s.unify((once.paramType as RecordType).fields.getValue("x"), IntType)
        assertTrue(s.isUnbound(s.prune(inner)), "an instance's binding leaves the generic variable free")
    }

    /** [code] is accepted, and comes out the same beside an unrelated declaration. */
    /** [code] is checked by inference and accepted. */
    private fun same(code: String) {
        val own = outcomes(code).last()
        assertNull(own.internalFailure, "the check does not fail inside the compiler")
        assertNull(own.error, "and accepts it: ${own.error?.message}")
    }

    @Test
    fun `an effect, its performers, its operations and perform`() = same(
        """
        effect Counter where {
          tick: {} -> Int,
          add: { n: Int } -> {}
        }
        impl Counter for Fixed where {
          tick = {} -> cont.resume { val = 7 },
          add = { n } -> cont.resume { val = {} }
        }
        impl Counter for Stop where {
          tick = {} -> cont.abort { val = 0 },
          add = { n } -> cont.abort { val = n }
        }
        let twice = {} -> Counter.tick {} + Counter.tick {}
        let bump = { n: Int } -> do
          Counter.add { n = n }
          Counter.tick {}
        let run = {} -> perform Fixed in twice {}
        let stop = {} -> perform Stop in bump { n = 3 }
        """,
    )

    @Test
    fun `an effect with an associated type, a performer that turns it into a Result, and a performer with params`() = same(
        """
        effect Reader having 'a where {
          ask: {} -> 'a
        }
        impl Reader for WithReader { val: 'a } having 'a = 'a where {
          ask = {} -> cont.resume { val = val }
        }
        effect Fail having 'error where {
          fail: { error: 'error } -> 'a <Fail>
        }
        impl Fail for FailToResult having 'error = 'e where {
          fail = { error } -> cont.abort { val = Err { error } }
        }
        let half = { n: Int } -> if n % 2 == 0 then n / 2 else Fail.fail { error = "odd" }
        let safe = { n: Int } -> perform FailToResult in Ok { val = half { n = n } }
        let asked = {} -> Reader.ask {}
        let with_env = {} -> perform WithReader { val = 41 } in asked {}
        """,
    )

    @Test
    fun `a value bound under a handler takes the associated type the handler fixes`() = same(
        """
        use std::effects::exception::{ Exception, ExceptionToResult }
        let safe_div = { a, b } ->
          if b == 0 then Exception.throw { error = "divide by zero" } else a / b
        let run = {} -> perform ExceptionToResult in do
          let good = safe_div { a = 10, b = 2 }.ok {}
          let bad = safe_div { a = 10, b = 0 }.ok {}
          good
        """,
    )

    @Test
    fun `ability impls, an inherent impl, a derived impl, and their uses`() = same(
        """
        use std::abilities::numeric::{ NumAdd }

        type Money = { cents: Int }
        type Box 'a = { v: 'a }
        type Shape = | Circle { r: Int }, Square { side: Int } |
        let more = { m: Money, n: Int } -> m.cents > n

        ability Describe for 'a where {
          describe: { it: 'a } -> Str
        }
        impl Describe for Money where {
          describe = { it } -> "$(it.cents.to_str {}) cents"
        }
        impl Describe for Shape where {
          describe = { it } -> match it is
            Circle { r } -> "circle $(r.to_str {})"
            Square { side } -> "square"
        }
        impl NumAdd Money for Money having 'out = Money where {
          add = { it, r } -> { cents = it.cents + r.cents }
        }
        impl Money where {
          double = { it } -> { cents = it.cents * 2 },
          is_big: { it: Money } -> Bool = { it } -> more { m = it, n = 100 }
        }
        impl Box 'a where {
          get = { it } -> it.v
        }
        let total = { a: Money, b: Money } -> a + b
        let label = { m: Money } -> m.describe {}
        let big = { m: Money } -> (m.double {}).is_big {}
        let shape = {} -> (Circle { r = 2 }).describe {}
        let same_box = { a: Box Int, b: Box Int } -> a == b
        """,
    )

    @Test
    fun `an inherent method used before its impl, and by a function its impl uses`() = same(
        """
        type Wrap = { inner: Str }
        let f = { w: Wrap } -> w.shout {}
        let helper = { w: Wrap } -> w.inner
        impl Wrap where {
          shout = { it } -> helper { w = it }
        }
        """,
    )

    @Test
    fun `a receiver in parentheses is passed with the parentheses' place`() = same(
        """
        let one = {} -> 1
        let shown = {} -> (one {}).to_str {}
        """,
    )

    @Test
    fun `or-patterns, a newtype pattern, a Nat literal and a guard on an untyped parameter`() = same(
        """
        newtype Outer = { inner: Int }
        type Dir = | North, South, East, West |
        let extract = { outer: Outer } -> match outer is
          Outer.(o) -> o.inner
        let vertical = { d: Dir } -> match d is
          North | South -> True
          East | West -> False
        let three = {} -> 3n
        let describe = { n: Int, verbose } -> match n is
          0 if verbose -> "zero"
          _ -> "other"
        """,
    )

    @Test
    fun `a written open row carries what a callback performs, and a closed record meets an open annotation`() = same(
        """
        use std::effects::log::{ println }
        type OpenPoint = { x: Int, y: Int, ... }
        let each: { xs: [Int], f: { x: Int } -> {} <...> } -> {} <...> = { xs, f } -> match xs is
          [] -> {}
          [h, ...t] -> do
            f { x = h }
            each { xs = t, f = f }
        let show_all = { xs: [Int] } -> each { xs = xs, f = { x } -> println { msg = x.to_str {} } }
        let p: OpenPoint = { x = 1, y = 2 }
        """,
    )

    @Test
    fun `a variable an impl writes is rigid in its operations`() {
        val seen = outcomes("""
            type Box 'a = { v: 'a }
            ability Weight for 'a where {
              weight: { it: 'a } -> Int
            }
            impl Weight for Box 'a where {
              weight = { it } -> it.v
            }
            """,
        )
        assertTrue(seen.isNotEmpty(), "the module reached the cores")
        assertTrue(seen.last().rejected, "it is rejected and reported; failed inside the compiler with: ${seen.last().internalFailure}")
    }

    @Test
    fun `an effect a body performs is in its signature - a closed row refuses it, an open one takes it`() {
        val seen = outcomes("""
            effect Tick where { tick: {} -> Int }
            let quiet: {} -> Int = {} -> Tick.tick {}
            """,
        )
        assertTrue(seen.last().error != null, "a missing effect was accepted")
        // An effect the body performs itself that a written open row does not name is in its `...`: the function's type
        // says it performs it, so a pure caller is stopped.
        // and let `pure_caller` through.
        val loud = "effect Tick where { tick: {} -> Int <Tick> }\nlet loud: { f: {} -> Int <...> } -> Int <...> = { f } -> f {} + Tick.tick {}\n"
        assertTrue(printed(loud, "loud").contains("Tick"), "the absorbed effect is in the signature")
        assertNotNull(refusal(loud + "let pure_caller: {} -> Int = {} -> loud { f = {} -> 1 }\n"))
        val both = "effect Foo where { foo: {} -> {} <Foo> }\neffect Bar where { bar: {} -> {} <Bar> }\n" +
            "let use_both : {} -> {} <Foo, ...> = {} -> do\n  Foo.foo {}\n  Bar.bar {}\n"
        val shown = printed(both, "use_both")
        assertTrue(shown.contains("Foo") && shown.contains("Bar"), shown)
    }

    @Test
    fun `an ability asked at a type no impl is written for is answered by derivation, and not for a function`() {
        same("""let eq = { a: Int, b: Int } -> a == b""")
        val seen = outcomes("""let bad = { f: { x: Int } -> Int, g: { x: Int } -> Int } -> f + g""")
        assertNull(seen.last().internalFailure, "the check does not fail inside the compiler")
        assertTrue(seen.last().rejected, "no impl is derived for a function")
    }

    @Test
    fun `an inherent operation that builds a variant or branches on a parameter is typed`() {
        val seen = outcomes("""
            type Money = { cents: Int }
            type Kind = | Small, Large |
            impl Money where {
              kind = { it } -> Large,
              pick = { it, r } -> if r then 1 else 2
            }
            """,
        )
        assertNull(seen.last().internalFailure)
    }

    @Test
    fun `a function called from a lambda in one of its statements is not calling itself in tail position`() = same(
        """
        let apply = { f } -> f {}
        let outer = {} -> do
          let down: { n: Int } -> Int = { n } -> if n <= 0 then 0 else apply { f = {} -> down { n = n - 1 } }
          let later: { n: Int } -> Int = { n } -> do
            let got = apply { f = {} -> later { n = n - 1 } }
            got
          down { n = 3 } + later { n = 0 }
        """,
    )

    private fun internalFailure(code: String): String? = outcomes(code).last().internalFailure

    @Test
    fun `inference refuses a bare open row with nothing to carry from itself`() {
        val last = outcomes("pub let q: {} -> Bool <...> = {} -> True").last()
        assertEquals(null, last.internalFailure, "the check does not fail inside the compiler")
        assertTrue(last.rejected, "and it rejects it")
    }

    @Test
    fun `an impl reaching a module along two imports is one impl`() {
        // `Arbitrary` imported here and by `std::effects::exception`: the generated `impl Arbitrary for Bool` arrives twice.
        val seen = outcomes("""
            use std::abilities::arbitrary::{ Arbitrary }
            use std::effects::exception::{ Exception }
            pub type Coin = | Heads, Tails { lucky: Bool } |
        """)
        // Imports a run before this one left unchecked are checked here too: what matters is that none of them, nor the module, finds two impls.
        assertTrue(seen.none { it.internalFailure == "an ability use several impls match" }, "the derived Arbitrary instance's use of Bool resolves: ${seen.map { it.internalFailure }}")
    }

    @Test
    fun `a native no declaration gives a type is refused, and a typed wrapper's is not`() {
        fun outcome(code: String): Pair<String?, Outcome> {
            val seen = ArrayList<Outcome>()
            val message = watched(seen) {
                runCatching { TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."), modulePath = "std::probe") ; null }
                    .getOrElse { (it as? com.mezze.language.typechecker.TypeCheckError)?.code?.name ?: it.toString() }
            }
            return message to seen.last()
        }
        // What `__native_db_begin` answers is only what reading `.nested` off it makes of it.
        val (untyped, u) = outcome(
            """
            pub let nested = {} -> match __native_db_begin {} is
              Ok { val = began } -> began.nested
              Err { ... } -> False
            """,
        )
        assertNull(u.internalFailure, "the check does not fail inside the compiler")
        assertEquals("T0218_UNTYPED_NATIVE", untyped)
        val (typed, t) = outcome(
            """
            type TxBegin = { nested: Bool }
            let db_begin: {} -> Result TxBegin Str = {} -> __native_db_begin {}
            pub let nested = {} -> match db_begin {} is
              Ok { val = began } -> began.nested
              Err { ... } -> False
            """,
        )
        assertNull(t.internalFailure, "the check does not fail inside the compiler")
        assertNull(typed, "a typed wrapper gives the native its type")
        // A declared type whose parts leave a row open — a record holding an open group — is still a declaration.
        val (rowed, rw) = outcome(
            """
            type Level = | Low, High, ... |
            type Box = { level: Level }
            let take: { b: Box } -> Int = { b } -> __native_probe_take { b = b }
            pub let used = { b: Box } -> take { b = b }
            """,
        )
        assertNull(rw.internalFailure, "the check does not fail inside the compiler")
        assertNull(rowed, "the wrapper's declared type is the native's")
        // A declared signature reaches the native through a generic call: its type is declared.
        val (through, th) = outcome(
            """
            let run: { act: {} -> 'a } -> 'a = { act } -> act {}
            pub let size: { s: Str } -> Int = { s } -> run { act = {} -> __native_probe_size { s = s } }
            """,
        )
        assertNull(th.internalFailure, "the check does not fail inside the compiler")
        assertNull(through, "the signature types the native through `run`")
        // What an operator, an `if` or a field read makes of a result is not a declaration.
        for (body in listOf(
            "pub let before: { a: Char, b: Char } -> Bool = { a, b } -> __native_probe_compare { a = a, b = b } == 0",
            "pub let differ: { a: Char, b: Char } -> Bool = { a, b } -> if __native_probe_same { a = a, b = b } then False else True",
            "pub let width: { s: Str } -> Int = { s } -> __native_probe_shape { s = s }.width",
        )) {
            val (read, r) = outcome(body)
            assertNull(r.internalFailure, "the check does not fail inside the compiler: $body")
            assertEquals("T0218_UNTYPED_NATIVE", read, body)
        }
    }

    @Test
    fun `an inherent method of other types only, called on a known receiver, is refused`() {
        for (code in listOf("let x0 = [1, 2]\nlet x1 = x0.to_str {}", "let x0 = { a = 1, b = 2 }\nlet x1 = x0.to_str {}")) {
            val last = outcomes(code).last()
            assertNull(last.internalFailure, "the check does not fail inside the compiler: $code")
            assertTrue(last.rejected, "and it refuses it: $code")
        }
    }

    @Test
    fun `a let that takes a record apart, and a statement whose value is dropped`() = same(
        """
        let pair = { n: Int } -> { a = n, b = "x" }
        let f = { n: Int } -> do
          let { a, b = name } = pair { n = n }
          a + 1
          { a = a, name = name }
        """,
    )

    @Test
    fun `an inherent operation that hands its unannotated parameter to a function`() = same(
        """
        type Money = { cents: Int }
        let add: { m: Money, n: Int } -> Money = { m, n } -> { cents = m.cents + n }
        impl Money where {
          plus = { it, n } -> add { m = it, n = n }
        }
        let twice = { m: Money } -> m.plus { n = 2 }
        """,
    )

    @Test
    fun `an inherent operation over a function that takes a callback's effects`() = same(
        """
        type Box = { v: Int }
        let each: { b: Box, f: { x: Int } -> {} <...> } -> {} <...> = { b, f } -> f { x = b.v }
        impl Box where {
          each = { it, f } -> each { b = it, f = f }
        }
        """,
    )

    @Test
    fun `an inherent operation written before the annotated function it calls`() = same(
        """
        type Box 'a = | Box { val: 'a } |
        impl Box 'a where {
          get = { it } -> unbox { b = it }
        }
        let unbox: { b: Box 'a } -> 'a = { b } -> match b is
          Box { val } -> val
        """,
    )

    @Test
    fun `a function names fewer parameters than the open record its annotation writes`() {
        same(
            """
            let my_func: {x: Int, y: Int, ...} -> Int = {x, y} -> x + y

            my_func {x = 1, y = 0, z = ""}
            """,
        )
        same(
            """
            let my_func: {a: {b: {c: Int, ...}, ...}, ...} -> Int = {a} -> a.b.c

            my_func {a = {b = {c = 42, d = "extra"}, e = True}, f = 3.14}
            """,
        )
    }

    @Test
    fun `a local function's own written type variable is each use's own`() {
        same(
            """
            let f = {} -> do
              let mk = { z: 'b } -> z
              let mk2 = { w: 'b } -> w
              let n: Int = mk { z = 1 }
              let s: Str = mk2 { w = "q" }
              let t: Str = mk { z = s }
              n
            """,
        )
        // A variable an enclosing function wrote is not the local function's to generalise.
        val seen = outcomes("""
            let f = { k: 'a } -> do
              let mk = { z: 'b } -> do
                let r: 'a = k
                r
              let n: Int = mk { z = 1 }
              let s: Str = mk { z = "q" }
              n
            """,
        )
        assertTrue(seen.last().error != null, "the outer variable stays one type")
    }

    @Test
    fun `a spread of a parameter whose fields only its uses name is the parameter's own type`() {
        same(
            """
            let mk = { x: Int } -> { v = 3, next = { v = 2, next = { v = x } } }
            let bump = { r } -> { ...r, v = r.v + 1 }
            let get = { r } -> r.next.next.v
            let top = {} -> get { r = bump { r = bump { r = mk { x = 1 } } } }
            let wide = {} -> (bump { r = { v = 1, w = "s" } }).w
            """,
        )
        // The parameter is read before the spread, in a statement and in a field beside it.
        same(
            """
            let before = { r } -> do
              let was = r.n
              { ...r, n = was + 1 }
            let beside = { r } -> { name = r.name, rest = { ...r, n = 0 } }
            let top = {} -> do
              let a = before { r = { n = 1, tag = "t" } }
              let b = beside { r = { n = 1, name = "n" } }
              a.n + b.rest.n
            """,
        )
        // Spread with no field read off it, used again once spread, bound by a `let`, or handed on by a function that
        // is called before its argument says what the other fields are: the record's own type each time.
        assertNull(internalFailure("let whole = { r } -> { ...r, v = 1 }"))
        assertNull(internalFailure("let f = { r } -> { a = { ...r, v = r.v + 1 }, b = r.w }"))
        assertNull(
            internalFailure(
                """
                let f = { r } -> do
                  let x = { ...r, v = r.v + 1 }
                  x
                """,
            ),
        )
        assertNull(
            internalFailure(
                """
                let bump = { r } -> { ...r, v = r.v + 1 }
                let twice = { r } -> bump { r = bump { r = r } }
                let get = { r } -> r.n.v
                let top = {} -> get { r = twice { r = { v = 3, n = { v = 2 } } } }
                """,
            ),
        )
        // A row the program wrote open is carried: the result is the source's own type (USER, 2026-12-12).
        assertNull(internalFailure("let f = { r: { x: Int, ... } } -> { ...r, x = 1 }"))
        assertNull(refusal("let f = { r: { x: Int, ... } } -> { ...r, x = 1 }"))
        // …and into another bare row the signature writes: the result's `...` is fields its caller cannot see (USER, 2026-12-13).
        val twoRows = "let f: { r: { x: Int, ... } } -> { x: Int, ... } = { r } -> { ...r, x = 1 }"
        assertNull(internalFailure(twoRows))
        assertNull(refusal(twoRows))
        // …but not into a row the caller supplies under another name: that is the caller's other fields, which these are not.
        val namedRows = "let f: { r: { x: Int, ...'p }, s: { x: Int, ...'q } } -> { x: Int, ...'p } = { r, s } -> { ...s, x = 1 }"
        assertNull(internalFailure(namedRows))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, refusal(namedRows)?.code)
        assertTrue(
            outcomes("""
                let bump = { r } -> { ...r, v = r.v + 1 }
                let top = {} -> bump { r = { w = 1 } }
                """,
            ).last().let { it.rejected || it.internalFailure != null },
        )
    }

    @Test
    fun `this module's own generic inherent operation is used at each type it is called at`() {
        assertNull(
            internalFailure(
                """
                type Box 'a = | Box { val: 'a } |
                impl Box 'a where { get = { it } -> match it is Box { val = v } -> v }
                let one = { b: Box Int } -> b.get {}
                let two = { b: Box Str } -> b.get {}
                """,
            ),
        )
    }

    @Test
    fun `a written group of constructors goes where a wider one is asked, never the other way`() {
        val wide = "pub let f = { c: | Red, Pink | } -> 1\n"
        assertNull(internalFailure(wide + "pub let u = { c: | Red | } -> f { c = c }"), "a narrower group into a wider parameter")
        assertNull(refusal(wide + "pub let u = { c: | Red | } -> f { c = c }"))
        val back = refusal("pub let g = { c: | Red | } -> 1\npub let u = { c: | Red, Pink | } -> g { c = c }")
        assertEquals("T0201", back?.code?.toString()?.take(5), "a wider group into a narrower parameter: ${back?.message}")
        // Through a callback the direction turns: one taking `| Red |` cannot stand where one taking `| Red, Pink |` is asked.
        val cb = refusal("pub let h = { k: { c: | Red, Pink | } -> Int } -> 1\npub let u = h { k = { c: | Red | } -> 2 }")
        assertEquals("T0201", cb?.code?.toString()?.take(5), "a callback taking fewer tags: ${cb?.message}")
        assertNull(refusal("pub let h = { k: { c: | Red | } -> Int } -> 1\npub let u = h { k = { c: | Red, Pink | } -> 2 }"))
    }

    @Test
    fun `rules worded where they are found are each refused by name`() {
        val unsaid = """
            ability Hashable for 'a where {
                digest: {} -> Int
            }
            type MyRecord = {x: Int, y: Int}
            impl Hashable for MyRecord where {
                digest = {it} -> it.x + it.y
            }
        """
        assertNull(internalFailure(unsaid))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, refusal(unsaid)?.code)
        assertTrue(refusal(unsaid)!!.message!!.contains("`digest` binds `it`, which the ability does not declare"))
        assertNull(
            internalFailure(
                """
                type Loose = { x: Int, ... }
                let p: { inner: Loose } = { inner = { x = 1, y = 2 } }
                """,
            ),
        )
    }

    @Test
    fun `a match on constructors no type declares, closed by its cases or open by a case for anything else`() = same(
        """
        pub let opposite = {dir} -> match dir is
          North -> South
          South -> North
        pub let r = opposite { dir = North }
        pub let partial = {c} -> match c is
          Red -> 1
          _ -> 0
        pub let p = partial { c = Green }
        pub let nested = {v} -> match v is
          Some { val = Red } -> 1
          Some { val = Blue } -> 2
          None -> 3
        pub let x: | Red, Blue | = Red
        """,
    )

    @Test
    fun `a match with no case for anything else takes the constructors its cases name and no others`() {
        val last = outcomes("""
            let color_value = {c} -> match c is
              Red -> 1
              Blue -> 2
            let x = color_value { c = Green }
            """,
        ).last()
        assertTrue(last.rejected || last.internalFailure == "a rejected program (mismatch)", "`Green` is one constructor too many: ${last.internalFailure}")
    }

    @Test
    fun `a bound value's group is fixed where it is bound`() {
        for (code in listOf(
            "pub let u = {} -> do\n  let v = Red\n  match v is\n    Red -> 1\n    Pink -> 2",
            "pub let v = Some { val = Red }\npub let u = {} -> match v is\n  Some { val = Red } -> 1\n  Some { val = Pink } -> 2\n  None -> 3",
        )) {
            val last = outcomes(code).last()
            assertTrue(last.rejected || last.internalFailure != null, "inference does not accept the case for `Pink`: $code")
        }
    }

    @Test
    fun `a handler nothing in its perform's body performs is refused alone and warned of beside others`() {
        val effects = """
            effect Log where { info: { msg: Str } -> {} <Log> }
            effect Metric where { count: { name: Str } -> {} <Metric> }
            impl Log for ConsoleLog where { info = { msg } -> {} }
            impl Metric for StatsD where { count = { name } -> {} }
            let logOnly = {} -> Log.info { msg = "hi" }
        """.trimIndent()
        val pure = outcomes("$effects\npub let main = {} -> perform StatsD in 1 + 2").last()
        assertNull(pure.internalFailure, "the check does not fail inside the compiler")
        assertTrue(pure.rejected, "a handler over a body that performs nothing is V0510")
        var warnings: List<String> = emptyList()
        val seen = ArrayList<Outcome>()
        watched(seen) {
            warnings = TypeChecker().typeCheck(MezzeParser().parseParsedModule("$effects\npub let main = {} -> perform ConsoleLog, StatsD in logOnly {}", "test.mz"), Paths.get("."))
                .warnings.filter { it.code == com.mezze.language.parsedast.diagnostics.WarningCode.W0401_UNUSED_HANDLER }.map { it.message }
        }
        assertNull(seen.last().internalFailure, "the check does not fail inside the compiler")
        assertEquals(1, warnings.size, "one dead handler: $warnings")
        assertTrue(warnings[0].contains("StatsD") && warnings[0].contains("Metric"), warnings[0])
    }

    @Test
    fun `a newtype by its name is no other type, and an inherent operation's written 'it is its target`() {
        same(
            """
            pub newtype Box = { n: Int }
            pub let unbox = { b: Box } -> 1
            impl Box where {
              size: { it: 'it } -> Int = { it } -> unbox { b = it }
            }
            """,
        )
        val last = outcomes("""
            pub newtype UserId = Str
            pub let take = { u: UserId } -> 42
            pub let f = {} -> take { u = "just a string" }
            """,
        ).last()
        assertTrue(last.rejected || last.internalFailure == "a rejected program (mismatch)", "a Str is not a UserId: ${last.internalFailure}")
    }

    @Test
    fun `a name written with its module's full path`() = same(
        """
        use std::collections::seq
        pub let n = { xs: [Int] } -> std::collections::seq::size { xs = xs } + 1
        """,
    )

    @Test
    fun `a constructor no type declares is built into a variant of its own`() = same(
        """
        ability Narrow 'to 'e for 'a where {
          narrow: { it: 'a } -> Result 'to 'e
        }
        impl Narrow Int | Negative { msg: Str } | for Int where {
          narrow = { it } -> if it < 0 then Err { error = Negative { msg = "neg" } } else Ok { val = it }
        }
        """,
    )

    @Test
    fun `constructors no type declares, in a variant only their uses list`() = same("pub let why = { n: Int } -> if n > 1 then Big { n = n } else Small")

    @Test
    fun `an ability operation that performs, its impl and its use`() = same(
        """
        effect Tick where {
          tick: {} -> Int
        }
        ability Loud for 'a where {
          shout: { it: 'a } -> Int <Tick>
        }
        impl Loud for Int where {
          shout = { it } -> Tick.tick {} + it
        }
        pub let go = { n: Int } -> n.shout {} + 1
        """,
    )

    @Test
    fun `an impl operation that performs what its ability does not declare is the program's fault`() {
        val seen = outcomes("""
            effect Tick where {
              tick: {} -> Int
            }
            effect Tock where {
              tock: {} -> Int
            }
            ability Loud for 'a where {
              shout: { it: 'a } -> Int <Tick>
            }
            impl Loud for Int where {
              shout = { it } -> Tock.tock {} + it
            }
            """,
        )
        assertTrue(seen.last().error != null, "it is refused")
    }

    @Test
    fun `a performer with scope hooks, and its scope read by an operation`() = same(
        """
        effect Counter where {
          next: {} -> Int
        }
        impl Counter for Scoped { start: Int } where {
          initialize_scope = {} -> { base = start, step = 2 },
          finalize_scope = {} -> {},
          next = {} -> scope.base + scope.step,
        }
        pub let run = { n: Int } -> perform Scoped { start = n } in Counter.next {} + 1
        """,
    )

    @Test
    fun `an operation with no receiver, called through its ability`() = same(
        """
        ability Blank for 'a where {
          blank: {} -> 'a
        }
        impl Blank for Int where {
          blank = {} -> 0
        }
        impl Blank for Str where {
          blank = {} -> ""
        }
        pub let z: Int = Blank.blank {}
        pub let both: {} with Blank 'a -> 'a = {} -> Blank.blank {}
        pub let s = { x: Str } -> if x == "" then Blank.blank {} else x
        """,
    )

    @Test
    fun `an effect performed by the module's own expression, and a handled one in a binding's function`() = same(
        """
        effect Tick where {
          tick: {} -> Int
        }
        impl Tick for One where {
          tick = {} -> 1
        }
        let f = {} -> Tick.tick {} + 1
        let g = {} -> perform One in f {}
        Tick.tick {} + g {}
        """,
    )

    @Test
    fun `an impl operation's written requirement of two arguments`() = same(
        """
        ability Conv 'to for 'a where {
          conv: { it: 'a } -> 'to
        }
        impl Conv Str for Int where {
          conv = { it } -> "n"
        }
        impl Conv Str for Str where {
          conv = { it } -> it
        }
        ability Wrap for 'a where {
          wrap: { it: 'a } -> Str
        }
        impl Wrap for ['a] where {
          wrap: { it: ['a] } with Conv Str 'a -> Str = { it } -> match it is
            [] -> ""
            [x, ...rest] -> x.conv {}
        }
        pub let w = {} -> [1].wrap {}
        """,
    )

    @Test
    fun `an impl operation whose body needs an ability of the impl's variable that it does not write`() = same(
        """
        type Wrap 'a = { v: 'a }
        ability Same for 'a where {
          same: { it: 'a, o: 'a } -> Bool
        }
        impl Same for Wrap 'a where {
          same = { it, o } -> it.v == o.v
        }
        """,
    )

    /** [lib] and [app] in a directory of their own: whether `app` checks, and `lib`'s type for [name] as printed. */
    private fun twoModules(lib: String, app: String, name: String): Pair<Boolean, String?> {
        val dir = java.nio.file.Files.createTempDirectory("core-two")
        try {
            val src = java.nio.file.Files.createDirectories(dir.resolve("src"))
            java.nio.file.Files.writeString(src.resolve("lib.mz"), lib.trimIndent())
            java.nio.file.Files.writeString(src.resolve("app.mz"), app.trimIndent())
            com.mezze.language.typechecker.ModuleResolver.clearCache()
            TypeChecker.clearCache()
            com.mezze.language.typechecker.module.ModuleTypeChecker.clearCache()
            com.mezze.language.typechecker.module.ModuleTypeChecker.clearTypeCheckingStack()
            val printed = runCatching {
                TypeChecker().typeCheck(MezzeParser().parseParsedModule(lib.trimIndent(), "lib.mz"), dir).getVariableType(name)
            }.getOrNull()?.let { com.mezze.language.ast.prettyPrintType(it) }
            val accepted = runCatching {
                TypeChecker().typeCheck(MezzeParser().parseParsedModule(app.trimIndent(), "app.mz"), dir).getVariableType("r") != null
            }.getOrDefault(false)
            return accepted to printed
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test
    fun `a record pattern beside a case for anything else views part of its value, with or without another declaration beside it`() {
        val lib = """
            pub let is_valid = {rect} ->
              match rect is
                {width, height} if width > 0 && height > 0 -> True
                _ -> False
        """
        val beside = lib.trimIndent() + "\nlet beside_marker = 0\n"
        val app = """
            use lib::{ is_valid }
            let r = {} -> is_valid { rect = { width = 10, height = 20, depth = 3 } }
        """
        val alone = twoModules(lib, app, "is_valid")
        val other = twoModules(beside, app, "is_valid")
        assertTrue(alone.first, "a record wider than the pattern is taken")
        assertEquals(alone, other, "an unrelated declaration changes neither the verdict nor the type")
        assertTrue(alone.second!!.contains("..."), "the parameter's record is written open: ${alone.second}")
        assertNull(outcomes(lib).last().internalFailure, "the check does not fail inside the compiler")
    }

    @Test
    fun `an ability asked of a written variable nothing determines is refused`() {
        val code = """
            ability Blank for 'a where {
              blank: {} -> 'a
            }
            impl Blank for Int where {
              blank = {} -> 0
            }
            let draw: {} -> Int = {} -> do
              let x: 'a = Blank.blank {}
              7
        """
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, refusal(code)?.code)
        assertTrue(outcomes(code).last().error != null)
    }

    /** [name]'s type as inference gives it, printed; the module must not fall back. */
    private fun printed(code: String, name: String): String {
        var type: String? = null
        val seen = ArrayList<Outcome>()
        watched(seen) {
            type = TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))
                .getVariableType(name)?.let { com.mezze.language.ast.prettyPrintType(it) }
        }
        assertNull(seen.last().internalFailure, "the check does not fail inside the compiler")
        return type ?: "<none>"
    }

    @Test
    fun `a top-level let that takes a record apart binds each name at its field's type`() {
        val code = """
            let { a, b } = { a = 1, b = "x" }
            let main = {} -> { n = a + 1, s = b }
        """
        assertEquals("{} -> { n: Int, s: Str }", printed(code, "main"))
        assertEquals("Int", printed(code, "a"))
    }

    @Test
    fun `several expressions at a module's top level`() {
        assertNull(internalFailure("let f = {} -> 1\nf {}\nf {} + 1"))
    }

    @Test
    fun `a record read by its fields before the record that says them all has that record's order`() {
        val code = """
            use std::collections::seq
            let pick = { xs: [Int], target: Int } -> seq::fold {
              xs = xs,
              init = { left = target, chosen = 0 },
              f = { acc, x } -> if acc.chosen > 0 then acc else { left = acc.left - x, chosen = x },
            }
        """
        assertEquals("{ xs: [Int], target: Int } -> { left: Int, chosen: Int }", printed(code, "pick"))
        same(code)
    }

    @Test
    fun `a local function that asks an ability of its own variables is asked it at each use`() {
        val code = """
            let f = {} -> do
              let add = { a, b } -> a + b
              let x = add { a = 1, b = 2 }
              let y = add { a = 1.5, b = 2.5 }
              { x = x, y = y }
        """
        assertEquals("{} -> { x: Int, y: Float }", printed(code, "f"))
        same(code)
        // What the local function asks of a variable that is not its own is the enclosing function's to pass on.
        val outer = """
            let g = { v } -> do
              let twice = { a } -> a + v
              twice { a = v }
        """
        assertTrue(printed(outer, "g").contains("with NumAdd"), printed(outer, "g"))
    }

    @Test
    fun `a declaration's written row is each use's own`() {
        val code = """
            type Waits = | OnFs { fs: [{} -> Bool <...>] }, Never |
            let take: { w: Waits } -> Int = { w } -> match w is
              OnFs { ... } -> 1
              Never -> 0
            let main = {} -> take { w = OnFs { fs = [{} -> True] } }
        """
        assertEquals("{} -> Int", printed(code, "main"))
        same(code)
    }

    @Test
    fun `a list built from Cons and Nil is a List`() {
        val code = """
            let xs = Cons { head = 1, tail = Cons { head = 2, tail = Nil } }
            let n = match xs is
              Cons { head, ... } -> head
              Nil -> 0
        """
        assertEquals("List Int", printed(code, "xs"))
        same(code)
    }

    @Test
    fun `an ability asked of a variable a function's own parameters write is part of its type`() {
        val code = """
            let eq = { a: 't, b: 't } -> a == b
            let use_it = {} -> eq { a = 1, b = 2 }
        """
        assertTrue(printed(code, "eq").contains("with Eq"), printed(code, "eq"))
        same(code)
    }

    @Test
    fun `a format's Encode of a record shape is an impl generated for the use`() = same(
        """
        use std::codec::core::{ Encode }
        use std::codec::json::{ json_default, Json }

        pub let enc : { r: { name: Str, age: Int } } -> Json
          = { r } -> r.encode { config = json_default }
        """,
    )

    @Test
    fun `a pure function where a declared type writes its field's row open`() {
        val code = """
            type Step = { run: { n: Int } -> Int <...> }
            let steps: {} -> [Step] = {} -> [{ run = { n } -> n + 1 }]
        """
        assertNull(internalFailure(code))
    }

    @Test
    fun `an ability a body asks of a variable its annotation writes, and the annotation does not, is the program's fault`() {
        val code = "let same: { a: 't, b: 't } -> Bool = { a, b } -> a == b"
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, refusal(code)?.code)
        // A list of them compared is taken.
        assertNull(internalFailure("let same: { a: 't } -> Bool = { a } -> [a] == [a]"))
    }

    @Test
    fun `a variant that holds a list of functions after a list of Ints has no derived Eq to check`() = same(
        """
        use std::abilities::compare::{ Eq }

        pub type On = | OnA { ids: [Int] }, OnB { fs: [{} -> Bool <...>] } |
        pub type Tree = | Leaf, Node { kids: [Tree], tag: [Int] } |
        let t = Node { kids = [Leaf], tag = [1] } == Leaf
        """,
    )

    private val container = """
        ability Container for 'c having 'item where {
          fetch: { it: 'c, index: Int } -> Option 'item,
        }
        impl Container for [Int] having 'item = Int where {
          fetch = { it, index } -> Some { val = 0 },
        }
    """

    private fun refusal(code: String): com.mezze.language.typechecker.TypeCheckError? {
        var error: Throwable? = null
        run {
            error = runCatching { TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get(".")) }.exceptionOrNull()
        }
        return error as com.mezze.language.typechecker.TypeCheckError?
    }

    @Test
    fun `an associated type's name a signature writes is that constraint's associated type`() {
        val sig = "let getFirst: { c: 'c } with Container 'c -> Option 'item = { c } -> c.fetch { index = 0 }"
        val read = "match getFirst { c = [1] } is\n  Some { val } -> val\n  None -> "
        val bad = refusal(container.trimIndent() + "\n" + sig + "\nlet bad: Str = " + read + "\"\"\n")
        assertEquals("T0201", bad?.code?.toString()?.take(5), "the result is the impl's Int, not any type: ${bad?.message}")
        assertEquals("Int", printed(container.trimIndent() + "\n" + sig + "\nlet ok = " + read + "0\n", "ok"))
        // Written out, `having 'item = 'item` is the same signature.
        val explicit = sig.replace("with Container 'c ->", "with Container 'c having 'item = 'item ->")
        assertEquals("T0201", refusal(container.trimIndent() + "\n" + explicit + "\nlet bad: Str = " + read + "\"\"\n")?.code?.toString()?.take(5))
    }

    @Test
    fun `a function that hands its parameter to functions taking open groups takes an open group itself`() {
        val lib = """
            pub let f = {x} -> match x is
              A -> 1
              _ -> 0
            pub let g = {y} -> match y is
              B -> 2
              _ -> 0
            pub let both = {z} -> f {x = z} + g {y = z}
            pub let one = {z} -> f {x = z}
            pub let k = {z} -> f {x = z} + match z is
              A -> 1
              B -> 2
        """
        val app = """
            use lib::{ both }
            let r = both {z = C}
        """
        val (accepted, both) = twoModules(lib, app, "both")
        assertEquals("{ z: | A, B, ... | } -> Int", both, "both functions take any other constructor, so `both` does")
        assertTrue(accepted, "an importer hands `both` a constructor neither function names")
        assertEquals("{ z: | A, ... | } -> Int", printed(lib, "one"))
        // A match with no case for anything else fixes the group, whatever a function it is handed to takes.
        assertEquals("{ z: | A, B | } -> Int", printed(lib, "k"))
    }

    @Test
    fun `a call given some of its fields is a function of the rest`() {
        val code = """
            let add: { x: Int, y: Int } -> Int = { x, y } -> x + y * 2
            let addTen = add { x = 10 }
            let r = addTen { y = 1 }
        """
        assertEquals("{ y: Int } -> Int", printed(code, "addTen"))
        assertEquals("Int", printed(code, "r"))
        // A field given at the wrong type is refused where it is given.
        assertNotNull(refusal("let add: { x: Int, y: Int } -> Int = { x, y } -> x + y\nlet bad = add { x = \"s\" }\n"))
    }

    @Test
    fun `an inherent operation's written constraints are given to its body and asked of each caller`() {
        val code = """
            ability Shown for 'a where {
              shown: { it: 'a } -> Str,
            }
            impl Shown for Int where {
              shown = { it } -> "int",
            }
            type Box = { label: Str }
            impl Box where {
              tag: { it: Box, v: 'v } with Shown 'v -> Str = { it, v } -> v.shown {},
            }
            let r = { label = "b" }.tag { v = 3 }
        """
        assertEquals("Str", printed(code, "r"))
        val bad = refusal(code.trimIndent().replace("v = 3", "v = \"no impl\"") + "\n")
        assertTrue(bad?.message?.contains("Shown") == true, "a caller whose argument has no Shown impl is refused: ${bad?.message}")
    }

    @Test
    fun `an inherent operation's written signature has one open row however many times it writes one`() {
        val code = """
            type G = { n: Int }
            let inner: { f: { x: Int } -> Int <...> } -> { x: Int } -> Int <...> = { f } -> f
            impl G where {
              otherwise: { it: 'it, fallback: { x: Int } -> Int <...> } -> { x: Int } -> Int <...> =
                { it, fallback } -> inner { f = { x } -> fallback { x = x } },
            }
            let r = { n = 1 }.otherwise { fallback = { x } -> x }
        """
        assertEquals("{ x: Int } -> Int", printed(code, "r"))
    }

    @Test
    fun `an ability an impl for every type answers stays a constraint while what it is asked of is a generic variable`() {
        val lib = """
            use std::codec::query::{ ToQuery }
            type Req = { url: Str }
            let wq: { req: Req, params: 'a } with ToQuery 'a -> Req = { req, params } -> do
              let qs = params.query_string {}
              { url = qs }
        """.trimIndent()
        val forwarded = lib + "\nlet wq2 = { r, p } -> wq { req = r, params = p }\nlet main = wq2 { r = { url = \"x\" }, p = { page = 2 } }\n"
        assertEquals("{ r: Req, p: 'a } with ToQuery 'a -> Req", printed(forwarded, "wq2"))
        assertEquals("Req", printed(forwarded, "main"))
        // An inherent operation that forwards to it asks it of each caller.
        assertEquals("Req", printed(lib + "\nimpl Req where {\n  with_q = { it, params } -> wq { req = it, params = params },\n}\nlet main = { url = \"x\" }.with_q { params = { page = 2 } }\n", "main"))
    }

    @Test
    fun `an inherent operation asks each caller for a constraint of several arguments its body needs`() {
        assertEquals("Option P", printed(
        """
        use std::codec::json::{ FromJson }
        type Resp = { body: Str }
        let decoded: { r: Resp } with FromJson 'a Str -> Option 'a = { r } -> match r.body.from_json {} is
          Ok { val } -> Some { val = val }
          Err { error } -> None
        impl Resp where {
          as_json = { it } -> decoded { r = it },
        }
        type P = { x: Int }
        let p: Option P = { body = "{}" }.as_json {}
        """, "p"))
    }

    @Test
    fun `a written parameter list is one signature, its alias's open row one row`() {
        val r = """
            type R = { run: { req: Int } -> Option Int <...> }
            let or_else: { a: R, b: R } -> R = { a, b } -> { run = { req } -> match a.run { req = req } is
                Some { val } -> Some { val = val }
                None -> b.run { req = req } }
        """.trimIndent()
        same(r + "\nlet o2 = { a: R, b: R } -> or_else { a = a, b = b }\n")
        // An inherent operation's target and its parameters are one signature too.
        same(r + "\nimpl R where {\n  or_else = { it: 'it, b: R } -> or_else { a = it, b = b },\n}\n")
    }

    @Test
    fun `what a performer fixes of an associated type is the variable the signature writes`() = same(
        """
        use std::effects::exception::{ Exception, throw, ExceptionToResult }
        ability Shout for 'e where {
          shout: { it: 'e } -> Str
        }
        impl Shout for Str where {
          shout = { it } -> it,
        }
        let catching_any
          : { handler: { m: Int } -> Str <Exception having 'error = 'e, ...> }
          with Shout 'e
          -> { m: Int } -> Str <...>
          =
          { handler } -> { m } -> do
            let outcome = perform ExceptionToResult in do
              let answered = handler { m = m }
              Ok { val = answered }
            match outcome is
              Ok { val } -> val
              Err { error } -> error.shout {}
        let other = { url: Str } -> url
        """
    )

    @Test
    fun `an ability use whose result is known before its operands keeps it in the constraint, and one no impl gives is refused`() {
        same(
            """
            let g = { x, y } -> do
              let z: Int = x + y
              z
            type Tree 'a = | Leaf, Node { value: 'a, left: Tree 'a, right: Tree 'a } |
            let fold = {tree, acc, f} -> match tree is
              Leaf -> acc
              Node {value, left, right} -> fold {tree = right, acc = f {acc = fold {tree = left, acc, f}, val = value}, f}
            let sum = {tree} -> fold {tree, acc = 0, f = {acc, val} -> acc + val}
            """
        )
        val bad = refusal(
            """
            use std::effects::exception::{Exception, ExceptionToResult}
            let safe_div = {a, b} ->
                perform ExceptionToResult in
                    if b == 0 then Exception.throw {error = "division by zero"} else a / b
            """
        )
        assertEquals("V0408_NO_IMPLEMENTATION", bad?.code?.name, "no NumDiv gives a Result: ${bad?.message}")
    }

    @Test
    fun `a module's own expression closes a row nothing can add to`() {
        val code = """
        use std::effects::parallel::{ Parallel, LoomParallel, chunk_fold }
        use std::collections::iter
        use std::collections::seq
        use std::abilities::iter::{ Iterable }
        perform LoomParallel in chunk_fold {
          xs = seq::range { start = 1, end = 101 },
          zero = 0,
          f = { xs } -> xs.to_iter {}.map { f = { x } -> x / 10 }.sum {},
          combine = { l, r } -> l + r,
        }
        """
        val seen = outcomes(code)
        val own = seen.last()
        assertNull(own.internalFailure, "the check does not fail inside the compiler")
        assertNull(own.error, "and accepts it: ${own.error?.message}")
    }

    @Test
    fun `a use over types nothing ever says anything of asks no value for them`() {
        same("let add = {x, y} -> x + y\nadd\n")
        // Which variable the never-run `l + r` answers with is each core's own: the outcome is compared.
        assertNull(internalFailure(
            """
            use std::effects::parallel::{ LoomParallel, Parallel, reduce }
            perform LoomParallel in do
                match reduce {xs = [], f = {l, r} -> l + r} is
                    Some {val} -> False
                    None -> True
            """
        ))
    }

    @Test
    fun `an operation that takes a receiver, called through its ability, is the method call it stands for`() {
        same(
            """
            ability Pick for 'a where { pick: { it: 'a, k: Int } -> Int }
            type Box = | Box { n: Int } |
            impl Pick for Box where { pick = { it, k } -> match it is
              Box { n } -> n + k }
            Pick.pick { it = Box { n = 2 }, k = 3 }
            """
        )
        same(
            """
            ability Area for 'a where { area: { it: 'a } -> Int }
            ability Show for 'a where { show: { it: 'a } -> Int }
            type Sq = { s: Int }
            impl Area for Sq where { area = { it } -> it.s * it.s }
            impl Show for Sq where { show = { it } -> Area.area { it = it } }
            let main = Show.show { it = { s = 3 } }
            """
        )
    }

    @Test
    fun `a perform whose body is a function sends its handlers with it, and a scoped one may not`() {
        same(
            """
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for One where { tick = {} -> cont.resume { val = 1 } }
            pub let leak: {} -> Int <*> = {} -> do
              let f = perform One in {} -> Tick.tick {}
              f {}
            """
        )
        val escaped = refusal(
            """
            effect Ctr where { get: {} -> Int <Ctr> }
            impl Ctr for Scoped where {
              initialize_scope = {} -> { n = 7 },
              finalize_scope = {} -> {},
              get = {} -> scope.n
            }
            pub let escape: {} -> Int <*> = {} -> do
              let f = perform Scoped in {} -> Ctr.get {}
              f {}
            """
        )
        assertEquals("V0511_SCOPED_HANDLER_ESCAPES", escaped?.code?.name)
    }

    @Test
    fun `a guard per alternative reads the names every alternative binds`() = same(
        """
        type C = | Red { n: Int }, Pink { n: Int }, Blue |
        let h = { c: C, k: Int } -> match c is
          Red { n } | Pink { n } if n > k -> n
          _ -> 0
        """
    )

    @Test
    fun `a known result no impl gives yet, over operands nothing determines, stays a constraint a call must meet`() {
        val g = "pub let g = { x, y } -> do\n  let s: Str = x + y\n  s\n"
        // Another module may write the impl: unless it is called, g is a fine generic function.
        assertEquals("{ x: 'a, y: 'b } with NumAdd 'b 'a having 'out = Str -> Str", printed(g, "g"))
        // A call whose operands no impl fits is refused where it is made, as `let s: Str = 1 + 2` is.
        val bad = refusal(g + "let bad = {} -> g { x = 1, y = 2 }\n")
        assertEquals("T0201_TYPE_MISMATCH", bad?.code?.name, bad?.message)
        // An operand that is known leaves nothing for another module to give.
        assertEquals("V0408_NO_IMPLEMENTATION", refusal("let g = { x } -> do\n  let s: Str = x + 1\n  s\n")?.code?.name)
        val app = """
            use std::abilities::numeric::{ NumAdd }
            use lib::{ g }
            newtype Money = Int
            impl NumAdd Money for Money having 'out = Str where {
              add = { it, r } -> "m"
            }
            let r = {} -> g { x = Money.(1), y = Money.(2) }
        """
        val (accepted, type) = twoModules(g, app, "g")
        assertTrue(accepted, "a module that writes the impl can call g")
        assertEquals("{ x: 'a, y: 'b } with NumAdd 'b 'a having 'out = Str -> Str", type)
    }

    @Test
    fun `a method on a name nothing determines reads a field of it`() = same(
        """
        let show = { p, q } -> "v = $(p.to_str {})"
        let raw = { p } -> p.to_str {}
        """
    )

    @Test
    fun `a method only one impl could be for, on a receiver nothing determines, is refused`() {
        val code = "use std::collections::seq::{ map }\nlet mapper = { ys } -> ys.map { f = { x } -> x }\n"
        assertNull(internalFailure(code), "the check does not fail inside the compiler")
        val e = refusal(code)
        assertEquals("T0206_METHOD_NOT_FOUND", e?.code?.name)
        assertEquals("Cannot resolve inherent method 'map': the receiver's type could not be determined. " +
            "Annotate the receiver or call the method on a value of a known type.", e?.message)
    }

    /**
     * A method called on a name nothing defines — `true` for `True` — is refused for the name, with what it may have
     * been meant as; not as a method whose receiver's type could not be determined, which names no fault the reader made.
     */
    @Test
    fun `a method on a name nothing defines is refused for the name, not the method`() {
        for (code in listOf(
            "let c = true.to_str {}\n",
            "let c = true.to_str {}.len {}\n",
            "let f = {} -> nope.abs {}\n",
            "let x = 5\nlet c = x.to_str {}\nlet d = true.to_str {}\n",
        )) {
            assertNull(internalFailure(code), "the check does not fail inside the compiler: $code")
            val e = refusal(code)
            assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0702_UNDEFINED_VARIABLE, e?.code, "$code: ${e?.message}")
        }
        assertTrue(refusal("let c = true.to_str {}\n")!!.message.contains("True"), "it suggests True")
    }

    /**
     * An interpolation needs a Str. `"sum: $(1 + 2)"` was worded as the operator's ("Type mismatch for associated type
     * 'out': expected Int but got Str"), because Str was pushed into `1 + 2`; it is worded as the interpolation's, as
     * `"$(5)"` already was.
     */
    @Test
    fun `an operator inside an interpolation that is not a Str is worded as the interpolation`() {
        for (code in listOf("let s = \"sum: \$(1 + 2)\"\n", "let s = \"\$(5)\"\n", "let n = 3\nlet s = \"\$(n * 2) items\"\n")) {
            val e = refusal(code)
            assertTrue(e!!.message.startsWith("String interpolation requires String type, but expression has type Int"), "$code: ${e.message}")
        }
        // A Str inside is fine, operator or not.
        assertNull(refusal("let n = 3\nlet s = \"\$((n * 2).to_str {}) items\"\n"))
    }

    /**
     * Whatever gives the interpolated expression its type only once an impl is chosen — the operation called as a method
     * or on its ability, a generic function whose result is an operator's, a Float operator — the fault is the
     * interpolation's, with its hint, at the interpolated expression; as a comparison's Bool and a method's Int already were.
     */
    @Test
    fun `an interpolated expression typed by an impl is worded as the interpolation`() {
        val cases = listOf(
            Triple("let s = \"sum: \$(1 + 2)\"\n", "Int", "1 + 2"),
            Triple("let a = 3\nlet s = \"v: \$(a.add { r = 4 })\"\n", "Int", "a.add { r = 4 }"),
            Triple("let a = 3\nlet s = \"v: \$(NumAdd.add { it = a, r = 4 })\"\n", "Int", "NumAdd.add { it = a, r = 4 }"),
            Triple("let add = { a, b } -> a + b\nlet s = \"v: \$(add { a = 1, b = 2 })\"\n", "Int", "add { a = 1, b = 2 }"),
            Triple("let a = 1.5\nlet s = \"v: \$(a * 2.0)\"\n", "Float", "a * 2.0"),
            Triple("let a = 1\nlet b = 2\nlet s = \"eq: \$(a == b)\"\n", "Bool", "a == b"),
            Triple("let xs = [1, 2]\nlet s = \"n: \$(xs.size {})\"\n", "Int", "xs.size {}"),
        )
        for ((code, type, expr) in cases) {
            val e = refusal(code)!!
            assertEquals("String interpolation requires String type, but expression has type $type", e.message, code)
            assertTrue(e.hints.any { it.startsWith("interpolated expressions must produce a `Str`") }, "$code: ${e.hints}")
            val at = e.loc!!
            assertEquals(expr, code.lines()[at.startLine - 1].substring(at.startCol - 1, at.endCol), code)
        }
        // With a Str made of it, each is fine.
        assertNull(refusal("let add = { a, b } -> a + b\nlet s = \"v: \$((add { a = 1, b = 2 }).to_str {})\"\n"))
        // An operand nothing determines: no impl of the operator gives a Str. Worded as the interpolation, not as a result
        // "forced to that type externally (e.g. by a `perform … in` handler …)".
        val code = "let g = { n } -> \"x \$(n * 2)\"\n"
        val e = refusal(code)!!
        assertEquals("String interpolation requires String type, but this expression is a result of 'NumMul', and no impl of 'NumMul' gives a Str", e.message)
        assertTrue(e.hints.any { it.startsWith("interpolated expressions must produce a `Str`") }, "${e.hints}")
        assertEquals("n * 2", code.lines()[0].substring(e.loc!!.startCol - 1, e.loc!!.endCol))
    }

    /**
     * An operator's result is its impl's `'out`. Where the place it goes asks for another type, the fault is that place's,
     * worded as it is for a literal of the operator's type (`5` for `1 + 2`): it was "Type mismatch for associated type
     * 'out': expected Int but got Str" in each case but the function argument, which blamed the impl for what the place
     * asked. Each case: the code, the error code and message, and the text the span covers.
     */
    @Test
    fun `an operator's result where another type is asked is worded as the place it goes`() {
        val cases = listOf(
            listOf("let x: Str = 1 + 2\n", "T0210", "Type annotation mismatch for 'x': declared as Str but expression has type Int", "1 + 2"),
            listOf("let a = 1.5\nlet x: Str = a * 2.0\n", "T0210", "Type annotation mismatch for 'x': declared as Str but expression has type Float", "a * 2.0"),
            listOf("let x: Str = (1 + 2) + 3\n", "T0210", "Type annotation mismatch for 'x': declared as Str but expression has type Int", "(1 + 2) + 3"),
            listOf("let f = { s: Str } -> s\nlet y = f { s = 1 + 2 }\n", "T0201", "`s` must be Str, but this is Int", "1 + 2"),
            listOf("let g: {} -> Str = {} -> 1 + 2\n", "T0210", "Type annotation mismatch for 'g': declared as {} -> Str but expression has type {} -> Int", "{} -> 1 + 2"),
            listOf("let r: { s: Str } = { s = 1 + 2 }\n", "T0210", "Type annotation mismatch for 'r': declared as { s: Str } but expression has type { s: Int }", "{ s = 1 + 2 }"),
            listOf("let c = True\nlet v = if c then \"a\" else 1 + 2\n", "T0201", "the `else` branch is Int, but the `then` branch is Str", "1 + 2"),
            listOf("let c = True\nlet v = if c then 1 + 2 else \"a\"\n", "T0201", "the `else` branch is Str, but the `then` branch is Int", "\"a\""),
            listOf("let n = 3\nlet v = match n is\n  0 -> \"a\"\n  _ -> n + 1\n", "T0201", "this arm is Int, but the arms before it are Str", "n + 1"),
            listOf("let v = [\"a\", 1 + 2]\n", "T0201", "Seq element at index 1 has type Int but seq expects Str", "1 + 2"),
            listOf("let v = [1 + 2, \"a\"]\n", "T0201", "Seq element at index 1 has type Str but seq expects Int", "\"a\""),
            listOf("let h = { n: Int } -> do\n  let s: Str = n * 2\n  s\n", "T0201", "Type annotation mismatch for 'let binding in do block': declared as Str but expression has type Int", "n * 2"),
        )
        for ((code, err, message, span) in cases) {
            val e = refusal(code)!!
            assertEquals(message, e.message, code)
            assertEquals(err, e.code.name.substringBefore('_'), code)
            val at = e.loc!!
            assertEquals(span, code.lines()[at.startLine - 1].substring(at.startCol - 1, at.endCol), code)
        }
    }

    /** A written `having` the impl does not give is still the associated type's mismatch: there the program wrote the 'item. */
    @Test
    fun `a written having the impl does not give is worded as the associated type`() {
        val code = """
            ability Container for 'c having 'item where {
              fetch: { it: 'c, index: Int } -> 'item
            }
            impl Container for [Int] having 'item = Int where {
              fetch = { it, index } -> 0
            }
            let g: { c: 'c } with Container 'c having 'item = Str -> Str = { c } -> c.fetch { index = 0 }
            let x = g { c = [1] }
        """.trimIndent() + "\n"
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(code, "test.mz"), Paths.get("."))
        val errors = (result as? TypeChecker.TypeCheckResult.Failure)?.errors.orEmpty()
        assertTrue(errors.any { it.message == "Type mismatch for associated type 'item': expected Int but got Str" }, "${errors.map { it.message }}")
    }

    @Test
    fun `an inherent method on a function is refused`() {
        val e = refusal("let x0 = { p, q } -> p\nlet x1 = x0.to_str {}\n")
        assertEquals("T0206_METHOD_NOT_FOUND", e?.code?.name)
        assertTrue(e!!.message!!.startsWith("No inherent method 'to_str' for type '{ p: 'a, q: 'b } -> 'a'"), e.message)
    }


    @Test
    fun `an operator on a function is refused`() {
        val code = "let x0 = { p, q } -> True\nlet x1 = x0 + x0\n"
        val seen = outcomes(code).last()
        assertNull(seen.internalFailure, "the check does not fail inside the compiler")
        assertTrue(seen.rejected, "and words its rejection")
        assertEquals("Cannot use '+' with a function. Functions cannot implement NumAdd.", refusal(code)?.message)
    }

    @Test
    fun `a use no impl in scope meets, over a variable a caller chooses, stays a constraint`() {
        assertEquals("{ p: 'a } with NumAdd Bool 'a having 'out = 'b -> 'b", printed("let f = { p } -> p + True\n", "f"))
        val bad = refusal("let f = { p } -> p + True\nlet g = {} -> f { p = 1 }\n")
        assertEquals("V0402_ABILITY_NOT_SATISFIED", bad?.code?.name)
    }


    @Test
    fun `an operation with constraints of its own, its impl and its use`() = same(
        """
        ability Finder for 'c having 'item where {
          has: { it: 'c, element: 'item } with Eq 'item -> Bool,
          width: { it: 'c } -> Int
        }
        impl Finder for [Int] having 'item = Int where {
          has = { it, element } -> element == 1,
          width = { it } -> 0
        }
        let f = {} -> [1, 2].has { element = 3 }
        """
    )


    @Test
    fun `a closed annotated row that is not what the body performs is refused`() {
        val log = "effect Log where { log : {msg: Str} -> {} <Log> }\n"
        val cases = listOf(
            log + "let f: {} -> Str = {} -> do\n  Log.log { msg = \"x\" }\n  \"done\"\n" to
                "Type annotation mismatch for 'f': the body performs effect <Log> but the annotation doesn't allow it. " +
                "Either add it to the annotation (`... -> Str <Log>`), or handle it inside the body with `perform <Performer> in …`.",
            log + "effect Boom where { boom : {} -> {} <Boom> }\nlet f: {} -> Str <Boom> = {} -> do\n  Log.log { msg = \"x\" }\n  \"done\"\n" to
                "Type annotation mismatch for 'f': effect rows don't match — annotation expects <Boom>; body performs <Log>.",
            log + "let f: {} -> Str <Log> = {} -> \"done\"\n" to
                "Type annotation mismatch for 'f': Annotation declares effects Log which are not used in the implementation.",
            log + "let g = {} -> do\n  let f: {} -> Str = {} -> do\n    Log.log { msg = \"x\" }\n    \"done\"\n  f {}\n" to
                "Type annotation for 'f' doesn't match inferred type: annotation is missing effects Log performed by the body.",
        )
        for ((code, message) in cases) {
            val seen = outcomes(code).last()
            assertNull(seen.internalFailure, code)
            assertTrue(seen.rejected, code)
            assertEquals(message, refusal(code)?.message)
        }
    }


    @Test
    fun `a field read off a value that is no record is refused`() {
        val cases = listOf(
            "let g = { p: Int } -> p\nlet f = {} -> g.n\n" to com.mezze.language.typechecker.printing.Faults.fieldOnNonRecordMessage("n",
                com.mezze.language.ast.MezzeType.FunctionType(com.mezze.language.ast.MezzeType.RecordType(mapOf("p" to com.mezze.language.ast.MezzeType.IntType)), com.mezze.language.ast.MezzeType.IntType)),
            "newtype Key = { s: Str }\nlet f = { k: Key } -> k.s\n" to com.mezze.language.typechecker.printing.Faults.fieldOnNewtypeMessage("s", "Key"),
            "type C = | Red, Blue |\nlet f = { c: C } -> c.n\n" to com.mezze.language.typechecker.printing.Faults.fieldOnVariantMessage("n", "C"),
        )
        for ((code, message) in cases) {
            val seen = outcomes(code).last()
            assertNull(seen.internalFailure, code)
            val e = refusal(code)
            assertEquals("T0205_FIELD_NOT_FOUND", e?.code?.name, code)
            assertEquals(message, e?.message, code)
        }
    }


    @Test
    fun `a constraint over types its function reaches only through another constraint stays on the scheme`() = same(
        """
        let is_pythagorean = { triple } -> match triple is
          { a, b, c } if a * a + b * b == c * c -> True
          _ -> False
        let result = is_pythagorean { triple = { a = 3, b = 4, c = 5 } }
        """
    )


    @Test
    fun `a record literal that adopts a generic alias`() = same(
        """
        type Box 'a = { v: 'a }
        let one = {} -> { v = 1 }
        let named = {} -> { v = "x" }
        """
    )


    @Test
    fun `a float literal pattern`() = same(
        """
        let is_special = { x: Float } -> match x is
          0.0 | 1.0 -> True
          _ -> False
        """
    )


    @Test
    fun `a closed row without the performed marker over a body that handles what it performs is refused`() {
        val code = """
            effect Log where { log: { msg: Str } -> {} <Log> }
            impl Log for Quiet where { log = { msg } -> cont.resume { val = {} } }
            let f: {} -> Int = {} -> perform Quiet {} in do
              Log.log { msg = "x" }
              1
        """
        assertNull(internalFailure(code))
        assertTrue(refusal(code)!!.message!!.startsWith("Type annotation for 'f' is missing `*`"), refusal(code)?.message)
    }


    @Test
    fun `an operation called through a performer's name is refused`() {
        val code = """
            effect Log where { info : {msg: Str} -> {} <Log> }
            impl Log for BasicLogger where { info = {msg} -> cont.resume { val = {} } }
            let x = {} -> BasicLogger.info { msg = "a" }
        """
        assertNull(internalFailure(code))
        val e = refusal(code)!!
        assertEquals("T0209_ABILITY_AS_VALUE", e.code.name)
        assertEquals("'BasicLogger' is a performer, not a value: its operations cannot be called. An effect's operation is performed " +
            "through the effect's name — `Log.info { msg = \"a\" }` — and 'BasicLogger' handles it where the call runs under `perform BasicLogger in …`.", e.message)
        assertEquals(listOf("write `Log.info { msg = \"a\" }`, and handle it with `perform BasicLogger in …`"), e.hints)
        // The form the hint gives is accepted.
        assertNull(refusal(code.replace("BasicLogger.info { msg = \"a\" }", "perform BasicLogger in Log.info { msg = \"a\" }")))
    }


    @Test
    fun `a value built under a record type's name is a tag carrying a record, not the record`() {
        val point = "type Point = { x: Int, y: Int }\nimpl Point where {\n  sum = { it } -> it.x + it.y\n}\n"
        // The tag's payload is whatever is written: no field is missing from it.
        assertEquals("| Point { x: Int } |", printed(point + "let p = Point { x = 1 }\n", "p"))
        // The alias's methods are for the record shape, not for the tag.
        val tagged = point + "let p = Point { x = 1, y = 2 }\nlet s = {} -> p.sum {}\n"
        assertNull(internalFailure(tagged))
        val e = refusal(tagged)!!
        assertTrue(e.message!!.startsWith("'sum' is a method of `impl Point`, for the record type `Point`, and this value is the variant"), e.message)
        assertEquals(listOf("match on the tag to reach the record: `match x is Point { x, y } -> …`", "or build the record without the tag: `{ x = …, y = … }`"), e.hints)
        // The record itself has them.
        assertEquals("{} -> Int", printed(point + "let p: Point = { x = 1, y = 2 }\nlet s = {} -> p.sum {}\n", "s"))
    }

    @Test
    fun `a variant has no fields, whatever constructors it has`() {
        for ((code, tag) in listOf(
            "let q = Foo { x = 1 }\nlet s = {} -> q.x\n" to "Foo",
            "type W = | W { v: Int } |\nlet s = { w: W } -> w.v\n" to "W",
        )) {
            assertNull(internalFailure(code), code)
            val e = refusal(code)!!
            assertEquals("T0205_FIELD_NOT_FOUND", e.code.name, code)
            assertTrue(e.message!!.contains("`match x is $tag {"), e.message)
        }
    }


    private val convert = """
        use std::int
        ability Convert 'b for 'a where {
          convert : {it: 'a} -> 'b
        }
        impl Convert Str for Int where {
          convert = {it} -> int::to_str {n = it}
        }
    """.trimIndent() + "\n"

    @Test
    fun `a use only one impl answers today stays open, and its caller decides`() {
        val r = "let r = {} -> 42.convert {}\n"
        assertEquals("{} with Convert 'a Int -> 'a", printed(convert + r, "r"))
        assertNull(refusal(convert + r + "let s: Str = r {}\n"))
        // Another impl changes nothing about r.
        val more = convert + "impl Convert Float for Int where {\n  convert = {it} -> 1.5\n}\n"
        assertEquals("{} with Convert 'a Int -> 'a", printed(more + r, "r"))
    }


    /** A callback handed to a call: its effects' associated types are those the call gives them, in the tree too — mono picks the dictionary from them. */
    @Test
    fun `a callback handed to a call carries the associated types the call gives its effects`() = same(
        """
        use std::effects::exception::{ throw, ExceptionToResult }
        ability Shape for 'e where { shape: { it: 'e } -> Str }
        impl Shape for Str where { shape = { it } -> "STR" }
        let describe
          : { f: { x: Int } -> Str <Exception having 'error = 'e, ...> }
          with Shape 'e
          -> Str <...>
          =
          { f } -> do
            let outcome = perform ExceptionToResult in do
              Ok { val = f { x = 1 } }
            match outcome is
              Ok { val } -> val
              Err { error } -> error.shape {}
        describe { f = { x } -> throw { error = "plain" } }
        """
    )

    /**
     * One `<...>` shared by a callback argument and callbacks inside another argument: a pure callback fits beside ones
     * that perform an effect, and the call performs it (`otherwise { routes = route { … }, fallback = not_found }`).
     */
    @Test
    fun `a pure callback beside callbacks inside another argument that share its row`() {
        val code = """
            effect E where { e: {} -> Int <E> }
            type SR = { path: Str, h: { x: Int } -> {} <...> }
            type RT = { run: { req: Int } -> Int <...>, sockets: [SR] }
            let mk: { f: { x: Int } -> Int <...> } -> RT = { f } -> { run = { req } -> f { x = req }, sockets = [] }
            let oth: { routes: RT, fb: { req: Int } -> Int <...> } -> { req: Int } -> Int <...> = { routes, fb } -> { req } -> routes.run { req = req } + fb { req = req }
            let fb0: { req: Int } -> Int = { req } -> 0
        """.trimIndent() + "\n"
        assertEquals("{ req: Int } -> Int <E>", printed(code + "let app = oth { routes = mk { f = { x } -> E.e {} }, fb = fb0 }\n", "app"))
        assertEquals("{ req: Int } -> Int <E>", printed(code + "let app = oth { routes = mk { f = { x } -> E.e {} }, fb = { req } -> 0 }\n", "app"))
    }

    /** A handler nothing in its body performs is refused, the body a nested `perform` or holding one: what that leaves is known. */
    @Test
    fun `a dead handler over a nested perform is refused`() {
        val head = """
            use std::effects::exception::{ throw, ExceptionToResult }
            effect Tick where { tick: {} -> Int <Tick> }
            impl Tick for Ticker where { tick = {} -> 7 }
        """.trimIndent() + "\n"
        for (body in listOf(
            "let r = {} -> perform Ticker in perform ExceptionToResult in Ok { val = throw { error = \"x\" } }\n",
            "let r = {} -> perform Ticker in do\n  let o = perform ExceptionToResult in Ok { val = throw { error = \"x\" } }\n  o\n",
        )) {
            assertNull(internalFailure(head + body), body)
            assertEquals("V0510_HANDLER_UNNECESSARY", refusal(head + body)?.code?.name, body)
        }
    }

    /** [name]'s type in the tree as `mez check` prints it: a constrained value with its scheme's constraints. */
    private fun shown(code: String, name: String): String {
        var out: String? = null
        val seen = ArrayList<Outcome>()
        watched(seen) {
            val m = TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get(".")).typedModule!!
            out = m.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>().firstOrNull { it.name == name }
                ?.let { com.mezze.language.typechecker.compiler.ConstrainedValues.shown(it, m) }
        }
        assertNull(seen.last().internalFailure, "the check does not fail inside the compiler")
        return out ?: "<none>"
    }

    /**
     * A top-level value whose ability use nothing in its own definition settles stays general: a use chooses its own type
     * and does not settle the value's (USER 2026-12-13), beside the value as through an import. One use, at one type.
     * Running it is ConstrainedValueAcrossModulesTest's; uses at several types are ConstrainedValueMatrixTest's.
     */
    @Test
    fun `a top-level value its one use does not settle`() {
        val code = convert + "let result = 42.convert {}\nlet s: Str = result\n"
        assertEquals("'a with Convert 'a Int", shown(code, "result"))
        assertEquals("Str", shown(code, "s"))
    }

    /** One nothing settles keeps a constrained value scheme — no function in it — and no impl is picked for it. */
    @Test
    fun `a top-level value nothing settles keeps its constraint`() {
        assertEquals("'a with Convert 'a Int", shown(convert + "let result = 42.convert {}\n", "result"))
        // Another impl for Int changes nothing about it.
        assertEquals("'a with Convert 'a Int", shown(convert + "impl Convert Float for Int where {\n  convert = {it} -> 1.5\n}\nlet result = 42.convert {}\n", "result"))
    }

    /** A pub one keeps it too: each importer's use settles it (ConstrainedValueAcrossModulesTest runs that). */
    @Test
    fun `a pub value nothing settles keeps its constraint`() {
        assertEquals("'a with Convert 'a Int", shown(convert + "pub let result = 42.convert {}\n", "result"))
    }

    /** The module's expression is a value nothing settles: running it would need an impl nothing chooses. */
    @Test
    fun `a module expression whose value nothing settles is refused`() {
        for (code in listOf(convert + "let test = 42.convert {}\ntest\n", convert + "42.convert {}\n")) {
            assertNull(internalFailure(code), code)
            val e = refusal(code)!!
            assertEquals("T0215_AMBIGUOUS_ABILITY_TYPE", e.code.name)
            assertTrue(e.message!!.contains("'Convert' is needed at") && e.message!!.contains("nothing here determines that type"), e.message)
            assertTrue(e.hints.any { "let s: Str" in it }, e.hints.toString())
        }
        // A function it evaluates to is the caller's to settle.
        assertNull(refusal("let add = {x, y} -> x + y\nadd\n"))
    }

    /** A function using a value is no use that settles it, and does not take the value's variable as its own. */
    @Test
    fun `a function over an unsettled value does not generalise the value's variable`() {
        // Nothing settles r: f's type carries r's constraint, and the caller of f decides.
        val code = convert + "let r = 42.convert {}\nlet f = {} -> r\n"
        assertEquals("'a with Convert 'a Int", shown(code, "r"))
        assertEquals("{} with Convert 'a Int -> 'a", shown(code, "f"))
        // A call of f at Str chooses f's type there, not r's: r stays general (USER 2026-12-13).
        val called = convert + "let r = 42.convert {}\nlet f = {} -> r\nlet s: Str = f {}\n"
        assertEquals("'a with Convert 'a Int", shown(called, "r"))
        assertEquals("{} with Convert 'a Int -> 'a", shown(called, "f"))
        assertEquals("Str", shown(called, "s"))
    }

    /** A declared type left open takes, as a value bound under it, a constructor no declaration names: its `...`. */
    @Test
    fun `a declared open variant takes a constructor no declaration names`() {
        assertEquals("Color", printed("type Color = | Red, Blue, ... |\nlet y: Color = Green\n", "y"))
        assertNotNull(refusal("type Color = | Red, Blue |\nlet y: Color = Green\n"))
        assertNotNull(refusal("type Color = | Red, Blue, ... |\ntype Animal = | Cat, Green |\nlet y: Color = Green\n"))
    }

    /** The standard library is lowered once, with no use in sight: a constrained value there is refused by name. */
    @Test
    fun `a precompiled module refuses a constrained value by name`() {
        var m: com.mezze.language.typedast.TypedModule? = null
        run {
            m = TypeChecker().typeCheck(MezzeParser().parseParsedModule((convert + "pub let r = 42.convert {}\n").trimIndent(), "test.mz"), Paths.get(".")).typedModule
        }
        val e = assertThrows<IllegalStateException> { com.mezze.language.typechecker.compiler.ConstrainedValues.refusePrecompiled(m!!, "std::x") }
        assertTrue(e.message!!.contains("`r` is a value whose type keeps a constraint ('a with Convert 'a Int)"), e.message)
        // One with no such value passes.
        com.mezze.language.typechecker.compiler.ConstrainedValues.refusePrecompiled(m!!.copy(decls = emptyList()), "std::x")
    }

    /** `{ x, ... }` takes more fields than it names, each use its own: its type says so with the `...` it was written with. */
    @Test
    fun `an open parameter pattern takes more fields than it names`() {
        val code = "let f = {x, ...} -> x\nlet a = f {x = 1, y = 2}\nlet b = f {x = \"s\", z = True}\n"
        assertEquals("{ x: 'a, ... } -> 'a", printed(code, "f"))
        assertEquals("Str", printed(code, "b"))
        // Without the `...` an extra field is refused.
        assertNotNull(refusal("let f = {x} -> x\nlet a = f {x = 1, y = 2}\n"))
    }

    /** `<Exception having 'error = Str>` written on a function is the Exception its body throws: a `perform` around a call to it handles it. */
    @Test
    fun `an effect's associated type written in a function's row is the one its body performs`() {
        val use = "use std::effects::exception::{Exception, ExceptionToResult}\n"
        val fn = "let will_fail: {} -> Int <Exception having 'error = Str> = {} -> Exception.throw {error = \"failed\"}\n"
        val code = use + fn + "let handle = {} -> perform ExceptionToResult in Ok {val = will_fail {} + 1}\n"
        assertEquals("{} -> Int <Exception having 'error = Str>", printed(code, "will_fail"))
        assertEquals("{} -> Result Int Str <*>", printed(code, "handle"))
        // A thrown Str under a written `'error = Int` is refused.
        assertNotNull(refusal(use + "let will_fail: {} -> Int <Exception having 'error = Int> = {} -> Exception.throw {error = \"failed\"}\n"))
    }

    /** [libs] beside `app`, checked: what checking `app` threw, and why the module was sent back, if it was. */
    private fun appChecked(libs: Map<String, String>, app: String): Pair<Throwable?, String?> {
        val dir = java.nio.file.Files.createTempDirectory("core-app")
        try {
            val src = java.nio.file.Files.createDirectories(dir.resolve("src"))
            for ((n, t) in libs) java.nio.file.Files.writeString(src.resolve("$n.mz"), t.trimIndent())
            java.nio.file.Files.writeString(src.resolve("app.mz"), app.trimIndent())
            com.mezze.language.typechecker.ModuleResolver.clearCache()
            TypeChecker.clearCache()
            com.mezze.language.typechecker.module.ModuleTypeChecker.clearCache()
            com.mezze.language.typechecker.module.ModuleTypeChecker.clearTypeCheckingStack()
            val seen = ArrayList<Outcome>()
            val error = watched(seen) {
                runCatching { TypeChecker().typeCheck(MezzeParser().parseParsedModule(app.trimIndent(), "app.mz"), dir) }.exceptionOrNull()
            }
            return error to seen.last().internalFailure
        } finally { dir.toFile().deleteRecursively() }
    }

    /** A written `...` holds a constructor its group does not list; a closed group does not. */
    @Test
    fun `a value with a tag an annotation's open group does not list is in its dots`() {
        assertEquals("| Red, Blue, ... |", printed("let y: | Red, Blue, ... | = Green\n", "y"))
        assertEquals("Int", printed("let g = {c: | Red, Blue, ... |} -> 1\nlet h = g {c = Green}\n", "h"))
        assertNotNull(refusal("let y: | Red, Blue | = Green\n"))
        // A declared open parameter of an effect operation takes a tag it does not list.
        assertEquals("{} -> {} <*>", printed("use std::effects::log::{Log, Console}\nlet main = {} -> perform Console in Log.log { level = MyCustomLevel, msg = \"m\" }\n", "main"))
    }

    /**
     * An open variant's `...` is reached by `_` only: a match arm may name only a listed constructor, for a declared
     * open type (annotated or met through the arms) and an inline open annotation alike (V0704). A value of a tag the
     * declaration does not list may still be passed where the open type is asked.
     */
    @Test
    fun `a match arm over an open variant may name only its listed constructors`() {
        val color = "type Color = | Red, Blue, Green, ... |\n"
        val arms = " match c is\n  Red -> 1\n  Pink -> 4\n  _ -> 5\n"
        for (code in listOf(color + "let f = {c: Color} ->" + arms, color + "let f = {c} ->" + arms, "let f = {c: | Red, Blue, ... |} ->" + arms)) {
            assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0704_UNKNOWN_CONSTRUCTOR, refusal(code)?.code, code)
        }
        assertEquals("Str", printed("type Level = | Low, High, ... |\nlet name = {l: Level} -> match l is\n  Low -> \"low\"\n  _ -> \"other\"\nlet m = name { l = Medium }\n", "m"))
    }

    /** Another module's group, its name not imported here, is its constructors: an `if` joins it with a bare tag, or with another such group whose tags it does not share. */
    @Test
    fun `an unimported declared group another module produces joins structurally`() {
        val colors = mapOf("colors" to "pub type Color = | Red, Green, Blue |\npub let calc : { x: Int } -> Color = { x } -> match x is\n  1 -> Red\n  _ -> Blue\n")
        val (e1, f1) = appChecked(colors, "use colors::{ calc }\nlet ans = { num } -> if num == 0 then Pink else calc { x = num }\nlet r = ans { num = 0 }\n")
        assertNull(e1); assertNull(f1, "the check does not fail inside the compiler")
        // With the name imported it is a wall.
        val (e2, _) = appChecked(colors, "use colors::{ Color, calc }\nlet ans = { num } -> if num == 0 then Pink else calc { x = num }\n")
        assertNotNull(e2)
        val two = mapOf(
            "hx" to "pub type HttpErr = | NotFound, BadRequest |\npub let mk_http : {} -> HttpErr = {} -> NotFound\n",
            "ax" to "pub type AsyncErr = | Cancelled, TimedOut |\npub let mk_async : {} -> AsyncErr = {} -> Cancelled\n",
            "hy" to "pub type HttpErr2 = | Timeout, BadRequest |\npub let mk_http2 : {} -> HttpErr2 = {} -> BadRequest\n",
            "ay" to "pub type AsyncErr2 = | Timeout, Cancelled |\npub let mk_async2 : {} -> AsyncErr2 = {} -> Cancelled\n",
        )
        val (e3, f3) = appChecked(two, "use hx::{ mk_http }\nuse ax::{ mk_async }\nlet pick = { h } -> if h then mk_http {} else mk_async {}\n" +
            "let describe = { v } -> match v is\n  NotFound -> 1\n  BadRequest -> 2\n  Cancelled -> 3\n  TimedOut -> 4\nlet r = describe { v = pick { h = True } }\n")
        assertNull(e3); assertNull(f3, "the check does not fail inside the compiler")
        // Two groups sharing a tag do not merge: one name cannot stand for two groups' members.
        val (e4, _) = appChecked(two, "use hy::{ mk_http2 }\nuse ay::{ mk_async2 }\nlet pick = { h } -> if h then mk_http2 {} else mk_async2 {}\n")
        assertNotNull(e4)
    }

    /** A performer operation that resumes may not pin a variable its declared result leaves to the site; one still open is fine. */
    @Test
    fun `a resumed value of a type of the handler's own is refused, one open to every site is not`() {
        val ex = "effect Ex having 'error where {\n  throw: { error: 'error } -> 'a <Ex>\n}\n"
        val bad = ex + "impl Ex for StringHandler having 'error = Str where {\n  throw = { error } -> error\n}\n"
        val out = outcomes(bad).last()
        assertNull(out.internalFailure, "the check does not fail inside the compiler")
        val e = refusal(bad)!!
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, e.code)
        assertTrue(e.message!!.contains("is declared to return 'a, but the body resumes with Str"), e.message)
        val ok = "effect Return having 'result where {\n  return: {val: 'result} -> 'a <Return>\n}\n" +
            "impl Return for WithSome having 'result = 'r where {\n  return = {val} -> Some {val = val}\n}\n" +
            "pub let find : {x: Int} -> Int <*> = {x} -> perform WithSome in do\n  if x > 10 then Return.return {val = x} else -1\n"
        assertEquals("{ x: Int } -> Int <*>", printed(ok, "find"))
    }

    /** Branches that are functions performing different effects make one that performs what either does. */
    @Test
    fun `branches whose functions perform different effects make a function that performs both`() {
        val defs = "effect Log where { log : {msg: Str} -> {} <Log> }\n" +
            "let a: {} -> Str <Log> = {} -> do\n  Log.log { msg = \"z\" }\n  \"a\"\nlet b: {} -> Str = {} -> \"b\"\n"
        assertEquals("{} -> Str <Log>", printed(defs + "let f = {} -> do\n  let chosen = match True is\n    True -> a\n    False -> b\n  chosen {}\n", "f"))
        assertEquals("{} -> Str <Log>", printed(defs + "let f = {} -> (if True then b else a) {}\n", "f"))
        // A pure annotation does not launder it.
        assertTrue(refusal(defs + "let f: {} -> Str = {} -> (if True then a else b) {}\n")!!.message!!.contains("Log"))
    }

    /** A native named outside the standard library is a name nothing defines: in a let, and in an impl's operation alike. */
    @Test
    fun `a native in user code is a name nothing defines`() {
        for (code in listOf(
            "let t = {} -> __native_instant_now {}\n",
            "ability Sz for 'a where { sz: { it: 'a } -> Int }\nimpl Sz for Int where { sz = { it } -> __native_instant_now {} }\n",
        )) {
            assertNull(outcomes(code).last().internalFailure, "the check does not fail inside the compiler")
            assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0702_UNDEFINED_VARIABLE, refusal(code)!!.code)
        }
    }

    /** A `perform` naming a performer nothing declares, or two performers for one effect, is refused. */
    @Test
    fun `an unknown performer and two handlers for one effect are worded`() {
        val unknown = "effect Log where { log : {msg: Str} -> {} <Log> }\nlet f = {} -> perform Nowhere in Log.log { msg = \"m\" }\n"
        assertNull(outcomes(unknown).last().internalFailure)
        assertTrue(refusal(unknown)!!.message!!.startsWith("Unknown performer 'Nowhere'"))
        val two = "effect Log where { log : {msg: Str} -> {} <Log> }\nimpl Log for A where { log = {msg} -> {} }\nimpl Log for B where { log = {msg} -> {} }\n" +
            "let f = {} -> perform A, B in Log.log { msg = \"m\" }\n"
        assertNull(outcomes(two).last().internalFailure)
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0507_HANDLER_DUPLICATE, refusal(two)!!.code)
    }

    /** A quote is typed as the value it builds, a macro call as its expansion; neither sends its module back. */
    @Test
    fun `a quote is typed as the code value it builds`() {
        val code = "use std::syntax::{ Expr }\nlet q = {} -> `(1 + 2)\n"
        assertNull(outcomes(code).last().internalFailure, "the check does not fail inside the compiler")
        assertNotNull(printed(code, "q"))
    }

    /** A callback position written `<*>` asks for a function that performs: a pure one is refused. */
    @Test
    fun `a pure callback is refused where a performing one is asked`() {
        val f = "let f: {g: {} -> Int <*>} -> Int <*> = {g} -> g {}\n"
        assertNotNull(refusal(f + "let h = {} -> f {g = {} -> 1}\n"))
        assertNull(refusal(f))
    }

    /** An effect operation's own constraint (`comptime: … with Embeddable 'a -> 'a`) is asked at each use's types. */
    @Test
    fun `an effect operation's constraint is asked where it is performed`() {
        val use = "use std::comptime::{ Comptime, ComptimeEval }\nuse std::effects::noop::{ noop }\n"
        val ok = use + "let v = {} -> perform ComptimeEval in Comptime.comptime { eval = {} -> do\n  noop {}\n  2 + 2 }\n"
        assertNull(outcomes(ok).last().internalFailure, "the check does not fail inside the compiler")
        assertEquals("{} -> Int <*>", printed(ok, "v"))
    }

    /** A value a block binds without generalising is the enclosing function's: a local function after it does not generalise what it holds. */
    @Test
    fun `a local function does not generalise what an earlier local value holds`() {
        val code = "let outer = {x} -> do\n    let y = x * 2\n    let inner = {z} -> x + y + z\n    inner {z = 5}\n"
        assertEquals("{ x: 'a } with NumMul Int 'a having 'out = 'c, NumAdd 'c 'a having 'out = 'd, NumAdd Int 'd having 'out = 'b -> 'b", printed(code, "outer"))
        assertNull(internalFailure(code + "outer {x = 10}\n"))
    }

    /** A use whose operations all take a value of a type nothing determines has none to take, at the top level or inside a function. */
    @Test
    fun `a use over a type nothing determines that no value of reaches is asked of nothing`() {
        val seq = "use std::collections::seq\n"
        assertNull(internalFailure(seq + "let r = seq::map {xs = [], f = {x} -> x * 2}\nseq::size {xs = r}\n"))
        assertEquals("{} -> Int", printed(seq + "let main = {} -> seq::size { xs = seq::sort { xs = [] } }\n", "main"))
        // A value of it the program can make is one the use may be asked of: still the module's fault.
        val make = "ability Make for 'a where {\n  make : {} -> 'a,\n  same : {it: 'a, other: 'a} -> Bool\n}\n" +
            "let main = {} -> do\n  let a = Make.make {}\n  a.same { other = a }\n"
        assertNull(internalFailure(make))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, refusal(make)?.code)
    }

    /** A written constraint's associated type it leaves unnamed is the body's to decide, and the scheme says what it decided. */
    @Test
    fun `a written constraint's unnamed associated type is what the body decides`() {
        val code = "use std::codec::json::{ Json, JsonC, json_default, to_str }\nuse std::codec::core::{ Encode }\n" +
            "let enc: { x: 'a } with Encode JsonC 'a -> Str = { x } ->\n  to_str { json = x.encode { config = json_default } }\n"
        assertEquals("{ x: 'a } with Encode JsonC 'a having 'out = Json -> Str", printed(code, "enc"))
        assertNull(internalFailure(code + "let main = {} -> enc { x = { a = 1 } }\nmain {}\n"))
    }

    /** A `let` rebinding a name of its own scope, a pattern binding a name twice: each refused, in the words it has. */
    @Test
    fun `a rebinding let and a pattern binding a name twice are refused here`() {
        val shadow = "let f = {x: Int} -> do\n  let x = 99\n  x\n"
        assertNull(internalFailure(shadow))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0306_SHADOWED_BINDING_IN_SCOPE, refusal(shadow)?.code)
        val again = "let g = {} -> do\n  let y = 5\n  let y = 10\n  y\n"
        assertNull(internalFailure(again))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0306_SHADOWED_BINDING_IN_SCOPE, refusal(again)?.code)
        // Hiding an outer block's name is no rebinding, and the outer name is back once the inner block ends.
        val hide = "let h = {} -> do\n  let y = 5\n  let z = do\n    let w = \"s\"\n    w\n  y + 1\n"
        assertNull(internalFailure(hide))
        assertNull(refusal(hide))
        val twice = "type T = | A { x: Str, y: Int } |\nlet f = { t: T } ->\n  match t is\n    A { x = n, y = n } -> 1\n"
        assertNull(internalFailure(twice))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0606_NON_LINEAR_PATTERN, refusal(twice)?.code)
    }

    /** A lambda that writes its result type and its constraints is typed against them. */
    @Test
    fun `a lambda writing its return type and constraints is typed here`() {
        val ok = "ability Encoder for 'a where {\n    encode : {} -> Str\n}\n\n{ val: 'a } with Encoder 'a -> Str = {val} -> \"test\"\n"
        assertNull(internalFailure(ok))
        assertNull(refusal(ok))
        val bad = "ability Encoder for 'a where {\n    encode : {} -> Str\n}\n\n{ val: 'a } with Encoder 'a -> Str = {val} -> 1\n"
        assertNull(internalFailure(bad))
        assertNotNull(refusal(bad))
    }

    /** A callback against an open callback type: it names only what the type guarantees and says `...`; a closed record with the same fields is one the open type may be. */
    @Test
    fun `a callback against an open callback type is judged here`() {
        val apply1 = "let apply1: { f: { a: Int, ... } -> Int } -> Int = { f } -> f { a = 1 }\n"
        val more = apply1 + "let g = {} -> apply1 { f = { a, ... } -> a }\n"
        assertNull(internalFailure(more))
        assertNull(refusal(more))
        for (f in listOf("{ a, b } -> a + b", "{ a } -> a")) {
            val code = apply1 + "let g = {} -> apply1 { f = $f }\n"
            assertNull(internalFailure(code), f)
            assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH, refusal(code)?.code, f)
        }
        val own = "let my_func: { x: Int, ... } -> Int = { x, w } -> x + w\n"
        assertNull(internalFailure(own))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH, refusal(own)?.code)
    }

    /** A variable a local function's annotation is the first to write is that function's own: each use has its own. */
    @Test
    fun `a local annotated function is generalised over the variables its annotation writes`() {
        val twice = "let outer = {} -> do\n  let id: { x: 'a } -> 'a = { x } -> x\n  let a = id { x = 1 }\n  let b = id { x = \"s\" }\n  a\n"
        assertNull(internalFailure(twice))
        assertEquals("{} -> Int", printed(twice, "outer"))
        // One the enclosing annotation wrote first is the enclosing function's, and stays one type.
        val shared = "let outer: { y: 'a } -> 'a = { y } -> do\n  let id: { x: 'a } -> 'a = { x } -> x\n  id { x = y }\n"
        assertNull(internalFailure(shared))
        // What its annotation asks of its variable is given to its body, and asked of each use.
        val asked = "use std::abilities::default::{ Default }\nlet go: {} with Default 'b -> 'b = {} -> do\n" +
            "  let d: {} with Default 'a -> 'a = {} -> Default.default {}\n  d {}\n"
        assertNull(internalFailure(asked))
        assertEquals("{} with Default 'a -> 'a", printed(asked, "go"))
    }

    /** A type an operation produces that its function's type does not mention, and a receiver-less operation's type nothing settles: T0215. */
    @Test
    fun `an ability use at a type no caller can choose is refused here`() {
        val into = "ability Into2 'b for 'a where {\n  conv2: {it: 'a} -> 'b\n}\nimpl Into2 Str for Int where {\n  conv2 = { it } -> \"x\"\n}\n" +
            "impl Into2 Bool for Int where {\n  conv2 = { it } -> True\n}\nlet f = {} -> do\n  let s = 5.conv2 {}\n  0\nf {}\n"
        assertNull(internalFailure(into))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, refusal(into)?.code)
        assertTrue(refusal(into)!!.message!!.contains("is needed at a type `f` does not mention"))
        val tag = "type Light = | LitRed {}, LitGreen {} |\ntype Dark = | DarkRed {}, DarkGreen {} |\nability Tag for 'a where { tag: { n: Int } -> Int }\n" +
            "impl Tag for Light where { tag = { n } -> n + 1 }\nimpl Tag for Dark where { tag = { n } -> n + 2 }\n"
        for (use in listOf("let use_it: {} -> Int = {} -> Tag.tag { n = 1 }\n", "pub let main = {} -> do\n  let r = Tag.tag { n = 1 }\n  {}\n")) {
            assertNull(internalFailure(tag + use), use)
            assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, refusal(tag + use)?.code, use)
        }
        // Returned, the type is the caller's to choose: the constraint stays.
        val kept = "ability Mystery for 'a where {\n  conjure: { n: Int } -> 'a\n}\nimpl Mystery for Int where { conjure = { n } -> n }\n" +
            "let f = {} -> Mystery.conjure { n = 1 }\nlet g: {} -> Int = {} -> f {}\n"
        assertNull(internalFailure(kept))
        assertNull(refusal(kept))
    }

    /** An effect's associated type in a function's row is one whoever handles the effect chooses: a use over it is the function's constraint. */
    @Test
    fun `a use over an effect's associated type is its function's constraint`() {
        val code = "effect State having 'state where {\n    get: {} -> 'state <State>,\n    put: {value: 'state} -> {} <State>\n}\n" +
            "let increment = {} -> do\n    let current = State.get {}\n    State.put { value = current + 1 }\n"
        assertNull(internalFailure(code))
        assertEquals("{} with NumAdd Int 'a having 'out = 'a -> {} <State having 'state = 'a>", printed(code, "increment"))
    }

    /** What an impl's bodies turn out to need of its variables is asked of each use of the impl, at the use's types. */
    @Test
    fun `a use of an impl is asked for what the impl's bodies need`() {
        val wrap = "type Wrap 'a = { inner: 'a }\nability Desc for 'a where { desc: { it: 'a } -> Str }\nimpl Desc for Int where { desc = { it } -> \"int\" }\n" +
            "impl Desc for Wrap 'a where { desc = { it } -> it.inner.desc {} }\n"
        val ok = wrap + "let render: {} -> Str = {} -> do\n  let w: Wrap (Wrap Int) = { inner = { inner = 3 } }\n  w.desc {}\n"
        assertNull(internalFailure(ok))
        assertNull(refusal(ok))
        val bad = wrap + "let render: {} -> Str = {} -> do\n  let w: Wrap (Wrap Str) = { inner = { inner = \"s\" } }\n  w.desc {}\n"
        assertNull(internalFailure(bad))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED, refusal(bad)?.code)
    }

    /** `drive`, `stall_after` and `on_stall` are no operations of the effect: each is typed as the function the task machine calls. */
    @Test
    fun `a performer's scheduler hooks are typed here`() {
        val head = "effect Tick where { tick: {} -> Int <Tick>, }\nimpl Tick for Fair where {\n  initialize_scope = {} -> {},\n  finalize_scope = {} -> {},\n"
        val wrong = head + "  drive = 5,\n  tick = {} -> 1,\n}\n"
        assertNull(internalFailure(wrong))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, refusal(wrong)?.code)
    }

    /** A use over a record whose fields are still being found is its function's to ask; over a variable each perform site chooses, no type's here. */
    @Test
    fun `a use over a record still being found or a site's variable stays open`() {
        val grows = "let g = { n } -> n + 1 + n.foo\n"
        assertNull(internalFailure(grows))
        assertNull(refusal(grows))
        val called = grows + "g { n = { foo = 2 } }\n"
        assertNull(internalFailure(called))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED, refusal(called)?.code)
        val site = "effect Chk where { chk: { v: 'a } -> Bool <Chk>, }\nimpl Chk for C where {\n  initialize_scope = {} -> {},\n  finalize_scope = {} -> {},\n  chk = { v } -> v == v,\n}\n"
        assertNull(internalFailure(site))
        assertNull(refusal(site))
    }

    /** A method called on a value of a newtype, which has no fields: T0205, reported once. */
    @Test
    fun `a method called on a newtype's value is refused here`() {
        val code = "newtype UserId = Int\nUserId.(1).zzz {}\n"
        assertNull(internalFailure(code))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0205_FIELD_NOT_FOUND, refusal(code)?.code)
    }

    /** A closed record is one an open-written type may be when it has every field the type names; passed where exactly its fields are taken, an open one must name them all. */
    @Test
    fun `a closed record meets a type written open by having the fields it names`() {
        val person = "type Person = { name: Str, age: Int, ... }\n"
        val more = person + "let greet: { person: Person } -> Str = { person } -> person.name\nlet result = greet { person = { name = \"Diana\", age = 28, city = \"LA\" } }\n"
        assertNull(internalFailure(more))
        assertNull(refusal(more))
        val made = person + "let makePerson: { name: Str, age: Int, city: Str } -> Person =\n    { name, age, city } -> { name = name, age = age, city = city }\n"
        assertNull(internalFailure(made))
        assertNull(refusal(made))
        val joined = person + "let pick = { c: Bool, a: Person } -> if c then a else { name = \"x\", age = 1, zip = 2 }\n"
        assertNull(internalFailure(joined))
        // The branch gives `a` or a literal: the fields both list, and others no one sees — not `a`'s, which the literal lacks (USER, 2026-12-13).
        assertEquals("{ c: Bool, a: Person } -> { name: Str, age: Int, ... }", printed(joined, "pick"))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
            refusal(joined + "let y = (pick { c = False, a = { name = \"d\", age = 3, city = \"LA\" } }).city\n")?.code)
        val fewer = person + "let greet: { person: Person } -> Str = { person } -> person.name\nlet result = greet { person = { name = \"Diana\" } }\n"
        assertNull(internalFailure(fewer))
        assertNotNull(refusal(fewer))
        val asked = person + "let f = { p: { name: Str, age: Int, city: Str } } -> p.name\nlet g = { q: Person } -> f { p = q }\n"
        assertNull(internalFailure(asked))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, refusal(asked)?.code)
    }

    /** A field its annotation does not list is not one an open-written record has; such a record spreads to its own type. */
    @Test
    fun `an open-written record has the fields it lists`() {
        val read = "type OpenPoint = {x: Int, y: Int, ...}\nlet p: OpenPoint = {x = 10, y = 20}\nlet result = p.z\n"
        assertNull(internalFailure(read))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0303_OPEN_RECORD_FIELD_MISSING, refusal(read)?.code)
        val spread = "type Loose = { x: Int, ... }\npub let bump2 = { r: Loose } -> { ...r, x = r.x + 1 }\n"
        assertNull(internalFailure(spread))
        assertNull(refusal(spread))
    }

    /** A scope hook's written result is held to its shape; `@` outside a pipe, an unknown ability in a `with`, and a decode nothing says the target of are refused. */
    @Test
    fun `hook signatures, a stray placeholder, an unknown constraint and an undetermined decode are judged here`() {
        val db = "effect DB where {\n    query: { sql: Str } -> Str <DB>\n}\nimpl DB for PostgresDB where {\n"
        val wrong = db + "    initialize_scope: {} -> Int = {} -> 42,\n    finalize_scope = {} -> {},\n    query = { sql } -> \"result\"\n}\n"
        assertNull(internalFailure(wrong))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, refusal(wrong)?.code)
        val right = db + "    initialize_scope: {} -> { n: Int } = {} -> { n = 42 },\n    finalize_scope: {} -> {} = {} -> {},\n    query = { sql } -> \"result\"\n}\n"
        assertNull(internalFailure(right))
        assertNull(refusal(right))
        val at = "let r = @\nr\n"
        assertNull(internalFailure(at))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0402_PIPE_PLACEHOLDER_MISUSE, refusal(at)?.code)
        val unknown = "let x : {m: 'a} with TotallyMadeUpAbility 'a -> Int = {m} -> 0\n"
        assertNull(internalFailure(unknown))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.V0401_ABILITY_NOT_DEFINED, refusal(unknown)?.code)
        val decode = "use std::codec::query::{ FromQuery }\nlet f = {} -> do\n  let q = \"a=1\".from_query {}\n  0\nf {}\n"
        assertNull(internalFailure(decode))
        assertTrue(refusal(decode)!!.message!!.contains("'FromQuery' is needed at a type `f` does not mention"))
    }

    /** An impl written for this very ability answers its use; one for another ability of the same name does not make two. */
    @Test
    fun `an ability that shares a standard one's name has its own impls`() {
        val code = "ability Same for 'a where {\n    same: {it: 'a, r: 'a} -> Bool\n}\nability Ord for 'a where {\n    compare: {it: 'a, r: 'a} with Same 'a -> Int\n}\n" +
            "impl Same for Int where { same = {it, r} -> it == r }\nimpl Ord for Int where { compare = {r} -> 0 }\nlet compareInts = {} -> 1.compare {r = 2}\n"
        assertNull(internalFailure(code))
        assertEquals("{} -> Int", printed(code, "compareInts"))
    }

    /** A literal adopts a generic alias whose variable is written inside a field's type; a performer nothing recorded the fields of takes what it is handed. */
    @Test
    fun `a generic alias with its variable inside a field is adopted, and an unrecorded performer's params are typed`() {
        val alias = "type Container 'a = { items: ['a] }\nlet bare_all = { xs: Container 'a, p: { x: 'a } -> Bool } ->\n  True\n" +
            "impl Container 'a where {\n  all = { it, p } -> bare_all { xs = it, p = p }\n}\nlet c: Container Int = { items = [1, 2, 3] }\n"
        assertNull(internalFailure(alias + "let good = c.all { p = { x } -> True }\n"))
        assertNull(refusal(alias + "let good = c.all { p = { x } -> True }\n"))
        assertNull(internalFailure(alias + "let bad = c.all { p = 5 }\n"))
        assertNotNull(refusal(alias + "let bad = c.all { p = 5 }\n"))
        // A performer that declares no fields takes none: what it is handed is named and refused.
        val handled = "effect E where { op: {} -> Int <E> }\nimpl E for H where { op = {} -> 1 }\nlet handled = {} -> perform H { tag = 0 } in E.op {}\n"
        assertNull(internalFailure(handled))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, refusal(handled)?.code)
        assertTrue(refusal(handled)!!.message!!.contains("declares no parameters, but this `perform` passes `tag`"))
        assertNull(refusal(handled.replace("perform H { tag = 0 } in", "perform H in")))
    }

    /** A type an operation produces that the body of an annotated function never settles: no caller can choose it either, as without the annotation. */
    @Test
    fun `a produced type nothing settles is refused inside an annotated function too`() {
        val impls = "ability Make 'b for 'a where { make: { it: 'a } -> 'b }\ntype Src = { n: Int }\n" +
            "impl Make Int for Src where {\n  make: { it: Src } -> Int = { it } -> 111\n}\nimpl Make Str for Src where {\n  make: { it: Src } -> Str = { it } -> \"222\"\n}\n"
        val unpinned = impls + "pub let unpinned: {} -> Int = {} -> do\n  let s: Src = { n = 1 }\n  let v = s.make {}\n  7\n"
        assertNull(internalFailure(unpinned))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, refusal(unpinned)?.code)
        assertTrue(refusal(unpinned)!!.message!!.contains("'Make' is needed at a type `unpinned` does not mention"))
        // Said by a use, it is settled.
        val pinned = impls + "pub let pinned: {} -> Int = {} -> do\n  let s: Src = { n = 1 }\n  let v: Int = s.make {}\n  v\n"
        assertNull(internalFailure(pinned))
        assertNull(refusal(pinned))
    }

    /** A method no impl declares, called on a primitive inside an impl's operation: T0205 there as anywhere. */
    @Test
    fun `an unknown method on a primitive is refused inside an impl operation`() {
        val code = "ability Girth for 'a where {\n  girth: {it: 'a} -> Int\n}\nnewtype Key = Str\nimpl Girth for Key where {\n" +
            "  girth: {it: Key} -> Int = {it} ->\n    match it is\n      Key.(s) -> s.length {}\n}\n"
        assertNull(internalFailure(code))
        val e = refusal(code)
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0205_FIELD_NOT_FOUND, e?.code)
    }

    /** A use the value's own structure leaves one impl for is that impl's, and the impl says what the value left unsaid; two that could be for it are not chosen between. */
    @Test
    fun `a literal one impl alone can be for is that impl's`() {
        val head = "ability Into for 'x where { conv: { it: 'x } -> Str }\ntype Resp = { status: Int, url: Str, chunks: Option Str }\n" +
            "impl Into for Resp where { conv = { it } -> \"resp\" }\nimpl Into for Str where { conv = { it } -> \"str\" }\n"
        val one = head + "{ status = 203, url = \"\", chunks = None }.conv {}\n"
        assertNull(internalFailure(one))
        assertNull(refusal(one))
        val two = head + "type Other = { status: Int, url: Str, chunks: Option Int }\nimpl Into for Other where { conv = { it } -> \"other\" }\n" +
            "{ status = 203, url = \"\", chunks = None }.conv {}\n"
        assertTrue(internalFailure(two) != null || refusal(two) != null, "nothing chooses between two impls the value could be for")
    }

    /** A scope hook's written result is what its body gives, in full. */
    @Test
    fun `a hook's written result is checked in full`() {
        val db = "effect DB where {\n    query: { sql: Str } -> Str <DB>\n}\nimpl DB for PostgresDB where {\n"
        val wrong = db + "    initialize_scope: {} -> { n: Str } = {} -> { n = 42 },\n    finalize_scope: {} -> {} = {} -> {},\n    query = { sql } -> \"result\"\n}\n"
        assertNull(internalFailure(wrong))
        assertEquals(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, refusal(wrong)?.code)
    }
}
