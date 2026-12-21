package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * TAIL RECURSION MODULO AN ASSOCIATIVE OPERATOR — the semantics an accumulator
 * transform must preserve.
 *
 * WHY IT EXISTS, AND WHY IT IS WRITTEN BEFORE THE TRANSFORM. A non-tail
 * self-recursion of the shape `f(n) = if c then <identity> else g(n) op f(args)`
 * can be run as a LOOP with an accumulator: measured 259 ps a frame against the
 * recursion's 2 056 — 7.9x, and past Java's 429-453, which is a real call because
 * C2 does not do this transform either. `BytecodeCompiler.associativeSelfRecursionOp`
 * detects the shape; the emission is the next piece.
 *
 * A MISFIRING TRANSFORM HERE DOES NOT CRASH — IT RETURNS A DIFFERENT NUMBER, the
 * same failure class `FusedTailLoop3PTest` was written for. Nothing in the suite
 * currently exercises non-tail recursion at all, so there is no net. Every case
 * below is chosen so that transforming when it MUST NOT, or reassociating wrongly
 * when it may, produces an answer that differs from the one asserted.
 *
 * These pass today, with no transform in the compiler. They must still pass after
 * it lands, which is the whole point of writing them first.
 */
class AssociativeRecursionLoopTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    /** ADD with identity 0 — the canonical shape, and `surface:37`'s `rsum`. */
    @Test
    fun `non-tail sum over ADD with a zero base`() {
        // 10+9+…+1 = 55. An accumulator that started at anything but 0 shifts it;
        // one that reassociated a non-associative op would not reach 55 either.
        assertEquals(
            55L,
            MezzeTestHelper.run(
                """
                let rsum = { n } -> if n <= 0 then 0 else n + rsum { n = n - 1 }
                rsum { n = 10 }
                """.trimIndent(),
            ),
        )
    }

    /** MUL with identity 1 — the other associative Int operator. */
    @Test
    fun `non-tail product over MUL with a one base`() {
        // 5! = 120. An accumulator seeded with 0 instead of 1 gives 0 — the single
        // likeliest implementation error, and it is loudly visible here.
        assertEquals(
            120L,
            MezzeTestHelper.run(
                """
                let rprod = { n } -> if n <= 0 then 1 else n * rprod { n = n - 1 }
                rprod { n = 5 }
                """.trimIndent(),
            ),
        )
    }

    /**
     * A BASE THAT IS NOT THE IDENTITY MUST NOT TRANSFORM.
     *
     * `g(n) op (g(n-1) op base)` equals `(base op g(n)) op g(n-1)` only when base is
     * a two-sided identity. With base 5 the recursive answer is 55+5 = 60; an
     * accumulator seeded at 0 and returning `acc` would give 55, and one seeded at 5
     * would give 60 only by accident of ADD's commutativity — so this pins that the
     * detector refuses a non-identity base rather than relying on luck.
     */
    @Test
    fun `a non-identity base keeps the recursive answer`() {
        assertEquals(
            60L,
            MezzeTestHelper.run(
                """
                let rbase = { n } -> if n <= 0 then 5 else n + rbase { n = n - 1 }
                rbase { n = 10 }
                """.trimIndent(),
            ),
        )
    }

    /**
     * SUBTRACTION IS NOT ASSOCIATIVE and must never be transformed.
     *
     * `3 - (2 - (1 - 0))` is 2. Left-associating as an accumulator gives
     * `((0 - 3) - 2) - 1` = -6. The two differ in sign as well as magnitude, so a
     * transform that ignored associativity cannot pass this by coincidence.
     */
    @Test
    fun `subtraction is not associative and keeps the recursive answer`() {
        assertEquals(
            2L,
            MezzeTestHelper.run(
                """
                let rsub = { n } -> if n <= 0 then 0 else n - rsub { n = n - 1 }
                rsub { n = 3 }
                """.trimIndent(),
            ),
        )
    }

    /**
     * BRANCHING RECURSION HAS NO ACCUMULATOR FORM. fib's body has TWO self-calls, so
     * the "exactly one operand may recurse" rule must refuse it. fib(10) = 55 —
     * the same number as the sum above, deliberately NOT relied on: fib(11) = 89 is
     * asserted instead so a mix-up between the two shapes is visible.
     */
    @Test
    fun `branching recursion is untouched`() {
        assertEquals(
            89L,
            MezzeTestHelper.run(
                """
                let fib = { n } -> if n < 2 then n else fib { n = n - 1 } + fib { n = n - 2 }
                fib { n = 11 }
                """.trimIndent(),
            ),
        )
    }

    /**
     * THE OPERAND ORDER IS OBSERVABLE WHEN THE SELF-CALL IS ON THE LEFT.
     * `f(n-1) op g(n)` right-associates the other way round from `g(n) op f(n-1)`.
     * For ADD the answers coincide, so this case uses the shape only to pin that
     * such a body still returns the recursive answer rather than being mangled.
     */
    @Test
    fun `self-call on the left of the operator still sums correctly`() {
        assertEquals(
            55L,
            MezzeTestHelper.run(
                """
                let rleft = { n } -> if n <= 0 then 0 else rleft { n = n - 1 } + n
                rleft { n = 10 }
                """.trimIndent(),
            ),
        )
    }

    // ---- with the transform EMITTING (the tests above pinned the answers first) ----

    @Test
    fun `a depth that overflowed the stack as recursion now completes`() {
        // 1e6 frames was a StackOverflow before the loop; the loop has no frames. Also the
        // strongest check that the loop is what runs: the recursion cannot produce this.
        assertEquals(
            500000500000L,
            MezzeTestHelper.run(
                """
                let rsum = { n } -> if n <= 0 then 0 else n + rsum { n = n - 1 }
                rsum { n = 1000000 }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `terms of mixed sign still sum correctly`() {
        // g(n) = n - 3 over 5..1 is 2, 1, 0, -1, -2. The loop is only exact while every
        // term shares a sign, so it must hand over to the recursion when the sign flips,
        // and the total must still be 0.
        assertEquals(
            0L,
            MezzeTestHelper.run(
                """
                let rmix = { n } -> if n <= 0 then 0 else (n - 3) + rmix { n = n - 1 }
                rmix { n = 5 }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `a sum past Int's 64 bits grows, as recursion or as a loop`() {
        // The GROWING Int (2026-12-21): 2^62 + 2^62 is 2^63, exactly — it used to be an error. A loop
        // rewrite that WRAPPED would return a negative number, which is what this still guards.
        assertEquals(
            "9223372036854775808",
            MezzeTestHelper.run(
                """
                let rbig = { n } -> if n <= 0 then 0 else 4611686018427387904 + rbig { n = n - 1 }
                rbig { n = 2 }
                """.trimIndent()
            ).toString()
        )
    }

    @Test
    fun `a sum just inside Int is not an error`() {
        assertEquals(
            4611686018427387904L,
            MezzeTestHelper.run(
                """
                let rbig = { n } -> if n <= 0 then 0 else 4611686018427387904 + rbig { n = n - 1 }
                rbig { n = 1 }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `a term that leaves 64 bits by itself grows, as recursion or as a loop`() {
        // The GROWING Int (2026-12-21): 2*2^62 + 1*2^62 + 0 = 13835058055282163712 exactly (it used to be
        // an error). A loop rewrite that wrapped any term would answer something else.
        assertEquals(
            "13835058055282163712",
            MezzeTestHelper.run(
                """
                let rterm = { n } -> if n <= 0 then 0 else (n * 4611686018427387904) + rterm { n = n - 1 }
                rterm { n = 2 }
                """.trimIndent()
            ).toString()
        )
    }

    @Test
    fun `a term that can trap keeps the recursion and its answer`() {
        // `100 / n` may divide by zero, so its evaluations must not be reordered; the
        // function is left as written. 100/1 + 100/2 + 100/3 + 100/4 = 100+50+33+25.
        assertEquals(
            208L,
            MezzeTestHelper.run(
                """
                let rdiv = { n } -> if n <= 0 then 0 else 100 / n + rdiv { n = n - 1 }
                rdiv { n = 4 }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `a general term over the parameter is summed correctly`() {
        // g(n) = n * n + 3, stepping by 2: n = 9,7,5,3,1 -> 84+52+28+12+4 = 180.
        assertEquals(
            180L,
            MezzeTestHelper.run(
                """
                let rsq = { n } -> if n <= 0 then 0 else (n * n + 3) + rsq { n = n - 2 }
                rsq { n = 9 }
                """.trimIndent()
            )
        )
    }

    /**
     * THE GROWING Int, DEEP (2026-12-21): the sum leaves 64 bits on the second term and the recursion is a
     * million deep. The loop must carry the growing sum itself — if overflow still sent the call back to the
     * original recursive body, this would be a million real frames and a stack overflow.
     */
    @Test
    fun `a million-deep sum past 64 bits stays a loop`() {
        assertEquals(
            "4611686018427387904000000",
            MezzeTestHelper.run(
                """
                let rdeep = { n } -> if n <= 0 then 0 else 4611686018427387904 + rdeep { n = n - 1 }
                rdeep { n = 1000000 }
                """.trimIndent()
            ).toString()
        )
    }
}

