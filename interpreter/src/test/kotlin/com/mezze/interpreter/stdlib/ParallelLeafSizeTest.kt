package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals

/**
 * Every splitting combinator of `std::effects::parallel` answers what its sequential
 * `seq` twin answers, at the sizes around where it starts to split, under each backend.
 *
 * Since 2026-12-19 the default backends choose the leaf size per input — one leaf per core,
 * at least 1024 — and each combinator asks for it ONCE and recurses with it (before, a fixed
 * 1024 made ~1000 joins for a million elements). An explicit `min_chunk` is the leaf size
 * exactly. So the sizes straddle 1024 (where a default scope starts to fork), and a small
 * explicit `min_chunk` forks deeply on an input of a few thousand, with odd sizes so the
 * halves are uneven. `ParallelEffectTest` covers each combinator's own behaviour on tiny
 * inputs, which never fork.
 *
 * One program per case returns the number of combinators that disagreed, so a failure
 * names the backend and size; the per-combinator detail is in the returned bit set.
 */
class ParallelLeafSizeTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        com.mezze.language.typechecker.TypeChecker.clearCache()
    }

    companion object {
        @JvmStatic
        fun cases() = listOf(
            "LoomParallel" to 0, "LoomParallel" to 1, "LoomParallel" to 1023, "LoomParallel" to 1024,
            "LoomParallel" to 1025, "LoomParallel" to 4099, "LoomParallel" to 100003,
            "OSThreadParallel" to 1025, "OSThreadParallel" to 100003,
            "LoomParallelWith { max_concurrent = 0, min_chunk = 7 }" to 3001,
            "LoomParallelWith { max_concurrent = 4, min_chunk = 64 }" to 4099,
            "DeterministicSequential" to 2049,
        ).map { org.junit.jupiter.params.provider.Arguments.of(it.first, it.second) }
    }

    @ParameterizedTest(name = "{0} over {1} elements")
    @MethodSource("cases")
    fun `every combinator agrees with its sequential twin`(backend: String, n: Int) {
        val out = MezzeTestHelper.run(
            """
            use std::effects::parallel
            use std::effects::parallel::{ Parallel, LoomParallel, LoomParallelWith, OSThreadParallel, DeterministicSequential }
            use std::collections::seq
            use std::option

            let bit = { ok, b } -> if ok then 0 else b

            let main = {} -> do
              let xs = seq::range { start = 0, end = $n }
              let even = { x } -> x % 2 == 0
              perform $backend in do
                let m = bit { ok = seq::equals { l = parallel::map { xs = xs, f = { x } -> x * 3 + 1 }, r = seq::map { xs = xs, f = { x } -> x * 3 + 1 } }, b = 1 }
                let f = bit { ok = seq::equals { l = parallel::filter { xs = xs, f = even }, r = seq::filter { xs = xs, p = even } }, b = 2 }
                let pp = parallel::partition { xs = xs, f = even }
                let sp = seq::partition { xs = xs, p = even }
                let p = bit { ok = seq::equals { l = pp.pass, r = sp.pass } && seq::equals { l = pp.fail, r = sp.fail }, b = 4 }
                let r = bit { ok = option::get_or { opt = parallel::reduce { xs = xs, f = { l, r } -> l + r }, def = -1 } == option::get_or { opt = seq::reduce { xs = seq::map { xs = xs, f = { x } -> x }, f = { acc, x } -> acc + x }, def = -1 }, b = 8 }
                let fo = bit { ok = parallel::fold { xs = xs, zero = 0, map_fn = { x } -> x * x % 7, combine = { l, r } -> l + r } == seq::fold { xs = xs, init = 0, f = { acc, x } -> acc + x * x % 7 }, b = 16 }
                let fi = bit { ok = option::get_or { opt = parallel::find { xs = xs, f = { x } -> x > $n / 3 }, def = -1 } == option::get_or { opt = seq::find { xs = xs, p = { x } -> x > $n / 3 }, def = -1 }, b = 32 }
                let an = bit { ok = parallel::any { xs = xs, f = { x } -> x == $n - 1 } == seq::any { xs = xs, p = { x } -> x == $n - 1 }, b = 64 }
                let al = bit { ok = parallel::all { xs = xs, f = { x } -> x < $n - 1 } == seq::all { xs = xs, p = { x } -> x < $n - 1 }, b = 128 }
                let c = bit { ok = parallel::count { xs = xs, f = even } == seq::count { xs = xs, p = even }, b = 256 }
                let cf = bit { ok = parallel::chunk_fold { xs = xs, zero = 0, f = { xs } -> seq::sum { xs = xs }, combine = { l, r } -> l + r } == seq::sum { xs = xs }, b = 512 }
                m + f + p + r + fo + fi + an + al + c + cf
            main {}
            """.trimIndent()
        )
        assertEquals(0L, out, "combinators that disagreed with seq (bit set: map 1, filter 2, partition 4, reduce 8, fold 16, find 32, any 64, all 128, count 256, chunk_fold 512)")
    }
}
