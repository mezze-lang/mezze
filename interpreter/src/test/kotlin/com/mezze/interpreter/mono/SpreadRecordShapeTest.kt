package com.mezze.interpreter.mono

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `SpreadRecord`'s specialisation, after the per-call scan of its constant
 * operand was hoisted into a `@Cached int`.
 *
 * WHY THE CHANGE. `entryNames` is a `@ConstantOperand(String[].class)`, and a
 * Bytecode DSL constant-operand ARRAY is a constant REFERENCE whose ELEMENTS do
 * not partial-evaluate — `arr.length` folds, `arr[i]` does not. The old guard
 * called `hasSingleSpread(entryNames)` and
 * `getSpreadSource(entryNames, values)`, so every execution ran a real loop of
 * `"__spread__".equals(entryNames[i])` — in the guard chain, and the generated
 * code calls it again inside the cache walk, and the body called it once more.
 * Both of those SELECT CODE, which is exactly what must not be read out of a
 * constant array. `bench/cases/recsplit`, N=2e8, controls flat at 423:
 *
 *     carried, spread      10 177 -> 3 160   3.2x
 *     spread, dropped       5 308 -> 1 059   5.0x
 *     Str, spread           8 270 -> 1 906   4.3x
 *     5-field spread       12 407 -> 5 118   2.4x
 *
 * WHAT THIS FILE GUARDS: the guard got NARROWER in form but must not change
 * which programs the fast path accepts, nor any answer. The cached index is -1
 * for anything but exactly one spread, and a non-record in the spread slot makes
 * the shape null — both send the call to `doGeneric`, which is where they went
 * before. Each case below is an ANSWER, because a wrong field map returns a
 * plausible record rather than failing.
 *
 * WHAT THESE TESTS CANNOT REACH, STATED BECAUSE IT MISLED ME FOR AN HOUR.
 * `MezzeTestHelper.run` is INTERPRETER-ONLY — no JIT — so a Truffle `@Cached`
 * specialisation never runs under it. Every case here therefore exercises the
 * GENERIC merge, not `doCachedShape`, and a break in the cached path is
 * invisible to this file. Verified: hardwiring `singleSpreadIndex` to 0 left all
 * of these passing, and so did running the same program through the BUILT app.
 * The guard for the cached path is `bench/cases/recsplit`, whose numbers move by
 * 2.4-5x when it works.
 *
 * AND A WRONG INDEX APPEARS TO BE UNREACHABLY SAFE. `shapeMatches` declines when
 * the claimed slot holds no record, which sends the call to the generic merge —
 * correct, merely slow. The one shape where that is not enough is a wrong index
 * landing on ANOTHER record-valued field, and I could not build a reachable
 * program for it: in a two-entry spread the spread is either FIRST, where an
 * index of 0 is right anyway, or LAST, where the explicit field before it is
 * dead and gets eliminated — the expression reduces to the source record. Said
 * as an observation, not a proof.
 *
 * AND IT CLOSES A LATENT NPE. The old guard evaluated
 * `getSpreadSource(entryNames, values).getShape()`, and `getSpreadSource`
 * returns null when the spread slot does not hold a record — so that guard would
 * have thrown rather than declining. `shapeMatches` returns false instead.
 */
class SpreadRecordShapeTest {

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent())

    @Test
    fun `a single spread overriding one field of two`() {
        assertEquals(31L, run(
            """
            let main = {} -> do
              let r = { a = 1, b = 7 }
              let s = { ...r, a = 24 }
              s.a + s.b
            main {}
            """,
        ), "24 + 7")
    }

    /** The order of the surviving fields is the SOURCE's order, not the write's. */
    @Test
    fun `the overridden field keeps the source's position`() {
        assertEquals("{a = 24, b = 7}", run(
            """
            let main = {} -> do
              let r = { a = 1, b = 7 }
              { ...r, a = 24 }
            main {}
            """,
        ).toString(), "a stays first because it is first in the source")
    }

    /**
     * A SPREAD CANNOT EXTEND THE SHAPE, and the typechecker says so:
     *
     *     Cannot add new field 'c' to record type. Only existing fields can be
     *     overridden. Available fields: a, b
     *
     * Worth pinning, because `BytecodeCompiler`'s own doc describes
     * `UpdateRecord` as "overrides existing names + EXTENDS the shape with
     * brand-new update names" — a capability the surface language does not
     * expose. Asserted as the error so the narrower rule is recorded where
     * someone reading the operation would look.
     */
    @Test
    fun `a spread cannot add a field the source lacks`() {
        val err = runCatching {
            run(
                """
                let main = {} -> do
                  let r = { a = 1, b = 2 }
                  let s = { ...r, c = 7 }
                  s.a + s.b + s.c
                main {}
                """,
            )
        }.exceptionOrNull()?.message ?: ""
        assertEquals(true, err.contains("a spread can only change the fields"),
            "expected the typechecker to refuse a new field in a spread, got: $err")
    }

    /** Every field overridden — the shape is the source's, no value survives. */
    @Test
    fun `a fully overridden spread takes all the new values`() {
        assertEquals(900L, run(
            """
            let main = {} -> do
              let r = { a = 1, b = 2 }
              let s = { ...r, a = 400, b = 500 }
              s.a + s.b
            main {}
            """,
        ), "400 + 500")
    }

    /**
     * TWO SPREADS ARE A TYPE ERROR — "A record may spread at most one source,
     * but this one spreads 2".
     *
     * THIS MATTERS FOR THE CHANGE. `singleSpreadIndex` returns -1 for anything
     * other than exactly one spread, sending the call to the generic merge; the
     * old guard's `hasSingleSpread` did the same. That branch is therefore
     * UNREACHABLE from valid Mezze, which makes the cached index strictly safer
     * than the argument I first made for it — there is no multi-spread program
     * whose behaviour it could change. The operation is more general than the
     * language.
     */
    @Test
    fun `two spreads are refused by the typechecker`() {
        val err = runCatching {
            run(
                """
                let main = {} -> do
                  let r = { a = 1, b = 2 }
                  let t = { a = 20, b = 3 }
                  let s = { ...r, ...t }
                  s.a + s.b
                main {}
                """,
            )
        }.exceptionOrNull()?.message ?: ""
        assertEquals(true, err.contains("at most one source"),
            "expected the typechecker to refuse two spreads, got: $err")
    }

    /**
     * POSITION DECIDES, AND THE OPERATION'S DOC SAYS OTHERWISE.
     *
     * `SpreadRecord`'s javadoc describes the merge as running "in insertion
     * order, with regular fields overriding same-named entries", which reads as
     * "an explicit field always wins". It does not. `{ a = 300, ...r }` with
     * `r = { a = 1, b = 2 }` gives a = 1: the SPREAD is written later and the
     * spread wins. The common spelling `{ ...r, a = i }` works for the same
     * reason in reverse — the explicit field is later there.
     *
     * So the rule is purely positional, later-wins, and the doc's clause is
     * true only of the order it happens to be read in. Pinned here in both
     * directions because the cached index must not change it, and because a
     * reader of that comment would otherwise get it backwards.
     */
    @Test
    fun `position decides which value survives, not explicit-versus-spread`() {
        assertEquals(3L, run(
            """
            let main = {} -> do
              let r = { a = 1, b = 2 }
              let s = { a = 300, ...r }
              s.a + s.b
            main {}
            """,
        ), "the spread comes later and wins: a = 1, b = 2")

        assertEquals(302L, run(
            """
            let main = {} -> do
              let r = { a = 1, b = 2 }
              let s = { ...r, a = 300 }
              s.a + s.b
            main {}
            """,
        ), "the explicit field comes later and wins: a = 300, b = 2")
    }

    /**
     * THE ONE SHAPE WHERE A WRONG CACHED INDEX IS NOT SAFE, so it is the one
     * that has to be tested.
     *
     * A wrong `singleSpreadIndex` usually degrades harmlessly: `shapeMatches`
     * finds no record at the claimed slot, the guard fails, and the call takes
     * the generic merge — correct, merely slow. Verified by hardwiring the index
     * to 0, which left all the other cases passing.
     *
     * It is NOT harmless when another field's VALUE is itself a record, because
     * then a wrong index finds a record there and spreads the wrong one. The
     * spread is written SECOND here on purpose: `entryNames` is
     * `[inner, __spread__]`, so an index of 0 lands on the explicit `inner`
     * field — which holds a record — and would merge `{ x = 9 }`'s fields
     * instead of `r`'s. Written spread-first, a wrong index of 0 happens to be
     * right and the test proves nothing, which is how the first draft of it
     * passed against the deliberate break.
     */
    @Test
    fun `a spread beside a record-valued field spreads the right record`() {
        assertEquals(101L, run(
            """
            pub type Inner = { x: Int }
            pub type Outer = { a: Int, inner: Inner }

            let main = {} -> do
              let r: Outer = { a = 100, inner = { x = 1 } }
              let s = { inner = { x = 9 }, ...r }
              s.a + s.inner.x
            main {}
            """,
        ), "the spread is LAST so it wins: a = 100 and inner = r's { x = 1 }")
    }

    /** Float fields, so the source shape is all-double rather than all-long. */
    @Test
    fun `a spread over float fields`() {
        assertEquals(9.5, run(
            """
            let main = {} -> do
              let r = { a = 1.5, b = 2.0 }
              let s = { ...r, a = 7.5 }
              s.a + s.b
            main {}
            """,
        ), "7.5 + 2.0")
    }

    /** Mixed storage: one Int, one Str — the source is neither all-long nor all-object-uniform. */
    @Test
    fun `a spread over mixed field types`() {
        assertEquals(5L, run(
            """
            use std::str
            let main = {} -> do
              let r = { n = 1, s = "abc" }
              let t = { ...r, n = 2 }
              t.n + str::size { s = t.s }
            main {}
            """,
        ), "2 + 3")
    }

    /** Repeated spreading of the result, which is the loop shape recsplit measures. */
    @Test
    fun `spreading a spread's result repeatedly`() {
        assertEquals(40L, run(
            """
            let main = {} -> do
              let go = { i, acc, r } ->
                if i <= 0 then acc + r.a
                else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
              go { i = 8, acc = 0, r = { a = 4, b = 7 } }
            main {}
            """,
        ), "4 + 8+7+6+5+4+3+2+1 + 0")
    }
}
