package com.mezze.interpreter.nodes.continuation

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A churned effect is forgiven at most `MAX_RECOVERIES` times.
 *
 * An effect whose handler is installed once per BATCH of operations (a `perform` around 20 000
 * draws, a handler per request) is quiet long enough to be forgiven, then churns straight back
 * on the next install — invalidate, deopt, recompile, every few batches. Measured 2026-12-20:
 * 98 ns a random draw under a per-pass perform against 5.2 under one outer perform. After the
 * cap the effect keeps the churned tier, which never deopts.
 */
class StabilityRecoveryCapTest {

    private fun churnPastLimit(a: StabilityAssumption) {
        repeat(StabilityAssumption.CHURN_LIMIT) {
            a.get()          // hand one out
            a.invalidate()   // ... and invalidate it: one churn
        }
    }

    @Test
    fun `an oscillating effect stops being forgiven after the cap`() {
        val a = StabilityAssumption("test-oscillating")
        repeat(StabilityAssumption.MAX_RECOVERIES) { round ->
            churnPastLimit(a)
            assertTrue(a.hasGivenUp(), "round $round: churn past the limit gives up")
            a.recover()
            assertFalse(a.hasGivenUp(), "round $round: a quiet run is forgiven (${round + 1} of ${StabilityAssumption.MAX_RECOVERIES})")
        }
        churnPastLimit(a)
        a.recover()
        assertTrue(a.hasGivenUp(), "forgiven ${StabilityAssumption.MAX_RECOVERIES} times and churned back: it stays on the churned tier")
    }

    @Test
    fun `reset still starts over`() {
        val a = StabilityAssumption("test-reset")
        repeat(StabilityAssumption.MAX_RECOVERIES) { churnPastLimit(a); a.recover() }
        churnPastLimit(a)
        a.reset()
        assertFalse(a.hasGivenUp(), "the test reset forgets the recovery count too")
        churnPastLimit(a)
        a.recover()
        assertFalse(a.hasGivenUp(), "after a reset the effect may be forgiven again")
    }
}
