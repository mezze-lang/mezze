package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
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
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The new inference core: what it is compared by, what it sends back to the
 * current core, and the two rules of its unifier that the current core's
 * substitution does not have — rigid variables and levels.
 */
class NewCoreTest {
    private fun outcomes(mode: CoreSwitch.Mode, code: String): List<CoreSwitch.Outcome> {
        val seen = ArrayList<CoreSwitch.Outcome>()
        CoreSwitch.watching(mode, { seen += it }) {
            // A rejected program throws; what the cores made of it is in [seen] either way.
            runCatching { TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get(".")) }
        }
        return seen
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
    fun `both cores build the same typed tree for the shapes the benchmark is made of`() {
        val seen = outcomes(CoreSwitch.Mode.DIFF, shapes)
        // The modules it imports are checked first when nothing has checked them yet; the program itself is the last.
        assertTrue(seen.isNotEmpty(), "the module was checked")
        assertNull(seen.last().fallback, "the new core handles every shape here")
        assertEquals(emptyList(), seen.last().differences.map { "${it.kind} at ${it.where}: ${it.old} / ${it.new}" })
    }

    @Test
    fun `under the new core the module does not fall back`() {
        val seen = outcomes(CoreSwitch.Mode.NEW, shapes)
        // The modules it imports are checked first; the program itself is the last.
        assertNull(seen.last().fallback)
    }

    @Test
    fun `a construct the new core does not handle sends the module back with its reason`() {
        val seen = outcomes(
            CoreSwitch.Mode.NEW,
            """
            let { a, b } = { a = 1, b = 2 }
            let main = {} -> a + b
            """,
        )
        // The modules it imports are checked first; the program itself is the last.
        assertEquals("a destructuring top-level let", seen.last().fallback)
    }

    @Test
    fun `a program the current core rejects is not accepted by the new one`() {
        val seen = outcomes(CoreSwitch.Mode.NEW, """let f = { x: Int } -> x + "a"""")
        assertTrue(seen.isNotEmpty() && seen.last().fallback != null, "a type error is the current core's to report")
    }

    private val loc = Loc("t.mz", 1, 1, 1, 2)
    private fun v(name: String, id: Int) = VarType(TypeVar(name, 0, id))

    @Test
    fun `trees equal up to a renaming of type variables are equal`() {
        val d = TreeDiff()
        d.expr(
            TypedVar("f", BindingRef.Local(0, 0), FunctionType(RecordType(mapOf("x" to v("'a", 1))), v("'a", 1)), loc),
            TypedVar("f", BindingRef.Local(0, 0), FunctionType(RecordType(mapOf("x" to v("'q", 9))), v("'q", 9)), loc),
        )
        assertEquals(0, d.total)
    }

    @Test
    fun `a renaming that is not one to one is a difference`() {
        val d = TreeDiff()
        d.expr(
            TypedVar("f", BindingRef.Local(0, 0), FunctionType(RecordType(mapOf("x" to v("'a", 1))), v("'b", 2)), loc),
            TypedVar("f", BindingRef.Local(0, 0), FunctionType(RecordType(mapOf("x" to v("'q", 9))), v("'q", 9)), loc),
        )
        assertEquals(listOf("TypedVar.type"), d.found.map { it.kind })
    }

    @Test
    fun `a different binding is a difference even when the types agree`() {
        val d = TreeDiff()
        d.expr(TypedVar("x", BindingRef.Local(0, 0), IntType, loc), TypedVar("x", BindingRef.Local(1, 0), IntType, loc))
        assertEquals(listOf("binding"), d.found.map { it.kind })
    }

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

    /** [code] goes through the new core and both cores build the same tree for it. */
    private fun same(code: String) {
        val seen = outcomes(CoreSwitch.Mode.DIFF, code)
        val own = seen.last()
        assertNull(own.fallback, "the new core handles the module")
        assertEquals(emptyList(), own.differences.map { "${it.kind} at ${it.where}: ${it.old} / ${it.new}" })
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
        val seen = outcomes(
            CoreSwitch.Mode.NEW,
            """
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
        assertTrue(seen.last().fallback?.startsWith("a rejected program") == true, "got: ${seen.last().fallback}")
    }

    @Test
    fun `an effect a body performs is not absorbed by a written row that does not name it`() {
        val seen = outcomes(
            CoreSwitch.Mode.DIFF,
            """
            effect Tick where { tick: {} -> Int }
            let quiet: {} -> Int = {} -> Tick.tick {}
            """,
        )
        assertTrue(seen.none { o -> o.differences.any { it.kind.startsWith("accepts-what-old-rejects") } }, "the new core accepted a missing effect")
        val open = outcomes(
            CoreSwitch.Mode.NEW,
            """
            effect Tick where { tick: {} -> Int }
            let loud: { f: {} -> Int <...> } -> Int <...> = { f } -> f {} + Tick.tick {}
            """,
        )
        assertTrue(open.last().fallback != null, "a `...` stands for the callback's effects, not the body's own")
    }

    @Test
    fun `an ability asked at a type no impl is written for is answered by derivation, and not for a function`() {
        same("""let eq = { a: Int, b: Int } -> a == b""")
        val seen = outcomes(CoreSwitch.Mode.NEW, """let bad = { f: { x: Int } -> Int, g: { x: Int } -> Int } -> f + g""")
        assertTrue(seen.last().fallback != null, "no impl is derived for a function")
    }

    @Test
    fun `an inherent operation the current core leaves partly untyped stays the current core's`() {
        val seen = outcomes(
            CoreSwitch.Mode.NEW,
            """
            type Money = { cents: Int }
            type Kind = | Small, Large |
            impl Money where {
              kind = { it } -> Large
            }
            """,
        )
        assertEquals("an inherent operation the current core leaves partly untyped", seen.last().fallback)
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
}
