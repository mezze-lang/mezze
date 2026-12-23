package com.mezze.interpreter

import com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A performer with a CONFIG RECORD installed once per batch must answer from the instance
 * installed for THAT batch.
 *
 * `perform SeededRandom { seed = s } in …` builds a new performer record on every install.
 * PerformD's `doCachedByImpl` (2026-12-20) caches by the performer's implementation — its shape
 * and the op's CallTarget — and reads the closure values (here: the seed) from the handler the
 * call resolves; it is what made a per-batch perform 40 -> 16 ns a draw. The risk it carries is
 * reading a STALE instance's closure. So: alternate two seeds over enough installs to churn the
 * effect past its limit (onto the churned tiers), and every batch must reproduce its own seed's
 * stream — seed 1's stream at batch 30 equals seed 1's at batch 0, and differs from seed 2's.
 */
class PerformerConfigPerBatchTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        HandlerChainRegistry.resetStabilityForTests()
    }

    @Test
    fun `every per-batch install answers from its own config`() {
        val result = MezzeTestHelper.run(
            """
            use std::effects::random
            use std::effects::random::{ SeededRandom }

            let draws = { k, acc } -> if k <= 0 then acc else draws { k = k - 1, acc = (acc * 31 + random::random_int { min = 0, max = 1000 }) % 1000000007 }
            let batch = { seed } -> perform SeededRandom { seed = seed } in draws { k = 50, acc = 0 }

            let check = { i, ok, fa, fb } -> if i <= 0 then ok else do
              let a = batch { seed = 1 }
              let b = batch { seed = 2 }
              check { i = i - 1, ok = ok && a == fa && b == fb, fa = fa, fb = fb }
            let run = {} -> do
              let first_a = batch { seed = 1 }
              let first_b = batch { seed = 2 }
              if first_a == first_b then 0 - 1 else if check { i = 40, ok = True, fa = first_a, fb = first_b } then 1 else 0
            run {}
            """.trimIndent())
        assertEquals(1L, result,
            "-1: the two seeds drew the same stream (the test proves nothing); 0: some batch answered from another batch's seed")
    }
}
