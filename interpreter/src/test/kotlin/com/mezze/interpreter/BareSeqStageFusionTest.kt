package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A seq `filter` / `map` whose result is KEPT is fused into a chain with a to-seq sink (2026-12-22,
 * ChainCanonicalizer.materializeBareStages): before, nothing consumed it, so it was never a chain and ran the
 * record-ABI native with a non-inlined predicate call per element (`bench/cases/filtercap` k5 9 815 -> 948
 * ps/elem, `qsort_pure` 49.8 -> 16.9 ms). These pin the answers of the shapes the pass now takes, including the
 * ones it must leave to their consumer.
 */
class BareSeqStageFusionTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `a kept filter with a capturing predicate keeps the right elements in order`() =
        assertEquals("[1, 4, 2, 3]", run("""
            use std::collections::seq
            let f = { pivot } -> do
              let ys = seq::filter { xs = [7, 1, 9, 4, 2, 5, 3], p = { x } -> x < pivot }
              ys.to_dbg {}
            f { pivot = 5 }
        """))

    @Test fun `a kept map over a range`() =
        assertEquals("[10, 11, 12, 13]", run("""
            use std::collections::seq
            let f = { k } -> do
              let ys = seq::map { xs = seq::range { start = 0, end = 4 }, f = { x } -> x + k }
              ys.to_dbg {}
            f { k = 10 }
        """))

    @Test fun `a filter of a filter`() =
        assertEquals("[6, 12, 18]", run("""
            use std::collections::seq
            let f = {} -> do
              let ys = seq::filter { xs = seq::filter { xs = seq::range { start = 1, end = 20 }, p = { x } -> x % 2 == 0 }, p = { x } -> x % 3 == 0 }
              ys.to_dbg {}
            f {}
        """))

    @Test fun `a filter feeding size is still right`() =
        assertEquals(33L, run("""
            use std::collections::seq
            seq::size { xs = seq::filter { xs = seq::range { start = 0, end = 100 }, p = { x } -> x % 3 == 1 } }
        """))

    @Test fun `a kept filter of strings`() =
        assertEquals("[\"bb\", \"ccc\"]", run("""
            use std::collections::seq
            use std::str
            let f = {} -> do
              let ys = seq::filter { xs = ["a", "bb", "ccc"], p = { x } -> str::size { s = x } > 1 }
              ys.to_dbg {}
            f {}
        """))

    @Test fun `pure quicksort by kept filters sorts`() =
        assertEquals("[1, 2, 3, 3, 5, 8, 9]", run("""
            use std::collections::seq
            let qsort = { xs: [Int] } -> do
              let len = seq::size { xs = xs }
              if len <= 1 then xs
              else do
                let pivot = match seq::get { xs = xs, i = 0 } is
                  Some { val } -> val
                  None -> 0
                let rest = seq::slice { xs = xs, start = 1, end = len }
                let lo = seq::filter { xs = rest, p = { x } -> x < pivot }
                let hi = seq::filter { xs = rest, p = { x } -> x >= pivot }
                seq::concat { xs = seq::push { xs = qsort { xs = lo }, x = pivot }, ys = qsort { xs = hi } }
            (qsort { xs = [5, 3, 9, 1, 8, 3, 2] }).to_dbg {}
        """))

    // The count is read into a record field with the size: `read_int {..} + seq::size { xs = ys }` reads 0 —
    // the single-use `let ys` moves past the read. That is a separate, older bug (with this pass and chain
    // fusion both off), pinned by its own test.
    @Test fun `an effectful predicate still runs once per element`() =
        assertEquals(704L, run("""
            use std::collections::seq
            use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr }
            let f = {} -> perform LocalMut in do
              let c = int_to_mut { n = 0 }
              let ys = seq::filter { xs = [1, 2, 3, 4, 5, 6, 7], p = { x } -> do
                incr { n = c, delta = 1 }
                x > 3 }
              { count = read_int { n = c }, size = seq::size { xs = ys } }
            let g = {} -> do
              let r = f {}
              r.count * 100 + r.size
            g {}
        """))
}
