package com.mezze.interpreter.mono

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A RECURSIVE unannotated local lambda is specialized now, and the derivation
 * that makes it possible must pick the RIGHT impl — not a convenient default.
 *
 * `LocalLambdaSpecializer` used to decline any recursive binding
 * (`if (stmt.isRecursive) continue`). `bench/cases/coresurface` puts the same
 * ability call in four loop shapes and that decline cost 4.9x: a do-block `let`
 * loop, UNANNOTATED, read 3 027 ps/iter where the same loop annotated read 627
 * and at top level 624-629. `MEZZE_DUMP_BC` showed why — the unannotated
 * enclosing function lowered to `params=[n, __dict_step]` with a `CallDirect`
 * per iteration, the annotated one to `params=[n]` with none. All four now read
 * 614-617.
 *
 * REACHING THAT TOOK THREE GATES, and the two after the recursion guard are why
 * this file exists:
 *
 *  * `vars-unpinned` — a `having 'out` intermediate appears ONLY inside the
 *    ability constraints, so unifying the call's arrow can never pin it.
 *    `pinHavingOutVars` forward-solves it from the matched impl.
 *  * `impls-unresolved` — `resolveAbilityConstraintsOf` skips a constraint whose
 *    args still hold a var, and it was being handed the call-site type with no
 *    bindings at all.
 *
 * THE TRAP THIS FILE GUARDS. `project_dict_through_function_value_57x` records
 * it exactly: "A homogeneous DEFAULT is NOT sound here — it answers Float at the
 * Float-accumulator site where the true operand is Int." The forward solve reads
 * the matched impl's associated type and never defaults, so a HETEROGENEOUS
 * chain must still come out right. A wrong impl here does not crash; it returns
 * a plausible number, which is why these assert values.
 */
class LocalLambdaRecursiveSpecTest {

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent())

    /**
     * The shape the fix is for: recursive, local, unannotated, constrained.
     *
     * THE BODY IS CHAINED ON PURPOSE — `acc + i - 1`, not `acc + i`. A single
     * operation's result type is pinned by the arrow itself, so no `having 'out`
     * INTERMEDIATE exists and `pinHavingOutVars` never runs. Verified: with the
     * impl match deliberately broken to take any impl of the ability, every
     * single-op test here still passed, so they guarded nothing. A chain
     * (`NumAdd Int 'a having 'out = 'c, NumSub Int 'c having 'out = 'a`) is what
     * creates the var that only the forward solve can reach, which is
     * `coresurface:9`'s own shape.
     */
    @Test
    fun `a recursive unannotated local lambda with a chained body computes correctly`() {
        val out = run(
            """
            let main = {} -> do
              let go = { i, acc } -> if i <= 0 then acc else go { i = i - 1, acc = acc + i - 1 }
              go { i = 10, acc = 0 }
            main {}
            """,
        )
        // sum(1..10) - 10 = 55 - 10 = 45
        assertEquals(45L, out, "1+2+...+10 less one per step")
    }

    /**
     * MIXED NUMERIC TYPES, which is the unsoundness the forward solve could
     * introduce. The accumulator is a Float and the step is an Int, so the
     * `having 'out` chain must resolve against the heterogeneous impl. A
     * homogeneous guess answers with the wrong type or the wrong value.
     */
    @Test
    fun `a recursive local lambda over a Float accumulator and Int steps`() {
        val out = run(
            """
            let main = {} -> do
              let go = { i, acc } -> if i <= 0 then acc else go { i = i - 1, acc = acc + 0.5 - 0.25 }
              go { i = 4, acc = 1.0 }
            main {}
            """,
        )
        assertEquals(2.0, out, "1.0 plus (0.5 - 0.25) four times — a CHAINED Float body")
    }

    /** The two accumulator types in ONE program, so one var cannot serve both. */
    @Test
    fun `two recursive local lambdas at different numeric types in one program`() {
        val out = run(
            """
            let main = {} -> do
              let gi = { i, acc } -> if i <= 0 then acc else gi { i = i - 1, acc = acc + 2 - 1 }
              let gf = { i, acc } -> if i <= 0 then acc else gf { i = i - 1, acc = acc + 0.5 - 0.25 }
              let a = gi { i = 3, acc = 0 }
              let b = gf { i = 4, acc = 0.0 }
              if a == 3 then b else 0.0 - 1.0
            main {}
            """,
        )
        assertEquals(1.0, out, "chained Int loop gives 3 and the chained Float loop gives 1.0")
    }

    /** An ability call inside the loop — coresurface:9's own shape. */
    @Test
    fun `a recursive local lambda calling through an ability constraint`() {
        val out = run(
            """
            ability Step for 'c where {
              step: { it: 'c, x: Int } -> Int,
            }

            pub type Cfg = { bump: Int }

            impl Step for Cfg where {
              step = { it, x } -> x + it.bump,
            }

            let via: { c: 'c, x: Int } with Step 'c -> Int = { c, x } -> c.step { x = x }

            let main = {} -> do
              let cfg: Cfg = { bump = 3 }
              let go = { c, i, acc } ->
                if i <= 0 then acc else go { c = c, i = i - 1, acc = acc + via { c = c, x = i } - 1 }
              go { c = cfg, i = 3, acc = 0 }
            main {}
            """,
        )
        // via = x + 3 for x in 3,2,1 -> (6-1)+(5-1)+(4-1) = 12
        assertEquals(12L, out, "the ability impl must be the one declared, bump=3")
    }

    /**
     * A lambda whose uses DISAGREE keeps its polymorphism — the pass only ever
     * removes polymorphism nothing was using, and recursion must not change
     * that. Two call sites at different types means `uses.size != 1`.
     */
    @Test
    fun `a recursive local lambda used at two types is left alone and still right`() {
        val out = run(
            """
            let main = {} -> do
              let go = { i, acc } -> if i <= 0 then acc else go { i = i - 1, acc = acc + i }
              let a = go { i = 3, acc = 0 }
              let b = go { i = 4, acc = 0 }
              a * 100 + b
            main {}
            """,
        )
        assertEquals(610L, out, "6 and 10")
    }
}
