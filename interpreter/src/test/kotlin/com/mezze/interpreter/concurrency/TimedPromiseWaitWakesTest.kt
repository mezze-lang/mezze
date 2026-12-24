package com.mezze.interpreter.concurrency

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A TIMED wait on promises (`scope_join_until`, `with_timeout` on a pending promise) now parks on `wait_on` of
 * each promise, woken by its settlement; its plain predicate was only polled by the task machine, at 1 ms, so a
 * call lasted ~1 ms however fast its tasks finished (asyncscope k3 on the built app: ~1 ms -> 12 us, 2026-12-24).
 * The interpreter harness does not take that poll path (both versions run 2 000 calls in ~0.5 s), so the A/B is
 * the evidence; these pin the RESULTS of the rewritten waits, including a promise that settles after a yield.
 */
class TimedPromiseWaitWakesTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun timed(src: String): Pair<Any, Double> {
        MezzeTestHelper.run(src.replace("CALLS", "20"))
        val t0 = System.nanoTime()
        val r = MezzeTestHelper.run(src.replace("CALLS", "$n"))
        return r to (System.nanoTime() - t0) / 1e9
    }

    private val n = 2000

    @Test
    fun `scope_join_until returns when its tasks finish`() {
        val (r, s) = timed("""
            use std::effects::async::{ Async, LoomAsync, scoped, scope_spawn, scope_join_until }
            use std::collections::seq
            perform LoomAsync in seq::fold { xs = seq::range { start = 0, end = CALLS }, init = 0, f = { acc, x } ->
              acc + scoped { f = { sc } -> do
                let a = scope_spawn { sc = sc, f = {} -> 1 }
                let b = scope_spawn { sc = sc, f = {} -> 1 }
                if scope_join_until { sc = sc, ps = [a, b], ms = 5000 } then 1 else 0 } }
        """.trimIndent())
        println("scope_join_until x$n: ${s}s")
        assertEquals(n.toLong(), r)
        assertTrue(s < LIMIT, "$n scope_join_until calls took ${s}s: each waited for the 1 ms poll")
    }

    @Test
    fun `with_timeout on a pending promise returns when it settles`() {
        val (r, s) = timed("""
            use std::effects::async::{ Async, LoomAsync, with_timeout, yield_now }
            use std::collections::seq
            perform LoomAsync in seq::fold { xs = seq::range { start = 0, end = CALLS }, init = 0, f = { acc, x } -> do
              let p = Async.spawn { f = {} -> do
                yield_now {}
                1 }
              acc + match with_timeout { ms = 5000, p = p } is
                Ok { val } -> val
                Err { ... } -> 0 }
        """.trimIndent())
        println("with_timeout x$n: ${s}s")
        assertEquals(n.toLong(), r)
        assertTrue(s < LIMIT, "$n with_timeout calls took ${s}s: each waited for the 1 ms poll")
    }

    companion object { const val LIMIT = 30.0 }
}
