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
        assertEquals(1, seen.size, "one module was checked")
        assertNull(seen[0].fallback, "the new core handles every shape here")
        assertEquals(emptyList(), seen[0].differences.map { "${it.kind} at ${it.where}: ${it.old} / ${it.new}" })
    }

    @Test
    fun `under the new core the module does not fall back`() {
        val seen = outcomes(CoreSwitch.Mode.NEW, shapes)
        assertEquals(listOf<String?>(null), seen.map { it.fallback })
    }

    @Test
    fun `a construct the new core does not handle sends the module back with its reason`() {
        val seen = outcomes(
            CoreSwitch.Mode.NEW,
            """
            use std::effects::log::{ Console, println }
            let main = {} -> perform Console in println { msg = "x" }
            """,
        )
        // The modules it imports are checked first; the program itself is the last.
        assertEquals("a perform", seen.last().fallback)
    }

    @Test
    fun `a program the current core rejects is not accepted by the new one`() {
        val seen = outcomes(CoreSwitch.Mode.NEW, """let f = { x: Int } -> x + "a"""")
        assertTrue(seen.isNotEmpty() && seen.all { it.fallback != null }, "a type error is the current core's to report")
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
}
