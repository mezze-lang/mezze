package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `map::filter` keeps exactly the entries its predicate keeps.
 *
 * Written 2026-12-19 for a fused route (kept keys from a compiled loop, then one walk) that
 * was measured SLOWER than the native and reverted — see perf/areas/maps.md. The value checks
 * stay, since `map::filter` on an Int-keyed trie now filters the trie in place
 * (`LongTrieMapStorage.filterByMask`), which is what they exercise.
 *
 * What could go wrong: an entry kept or dropped against its predicate, a value landing on
 * another key, the order assumption between `keys_seq` and the map's own walk. So every
 * check reads the result back BY KEY and against the predicate, over Int keys (the trie
 * path) and String keys (the general path), with the parameters in either order, with a
 * capture, and at the edges (nothing kept, everything kept, empty map).
 */
class MapFilterTest {
    private val emitted = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        BytecodeCompiler.FUSED_EMITS.set(emitted)
    }

    @AfterEach
    fun tearDown() {
        BytecodeCompiler.FUSED_EMITS.remove()
    }

    private fun run(body: String): Any =
        MezzeTestHelper.run(
            "use std::collections::seq\nuse std::collections::map\nuse std::option\nuse std::int\n\n$helpers\n\n${body.trimIndent()}",
        )

    /** Keys 7i -> i for i < n; counts keys whose presence in `f` matches `want` and whose value is i. */
    private val helpers = """
        let build = { i, n, m } -> if i >= n then m else build { i = i + 1, n = n, m = map::insert { m = m, k = i * 7, v = i } }
        let check = { i, n, f, acc } -> if i >= n then acc
          else do
            let want = (i * 3) % 5 < 2
            let got = option::get_or { opt = map::get { m = f, k = i * 7 }, def = 0 - 1 }
            let ok = if want then got == i else got == 0 - 1
            check { i = i + 1, n = n, f = f, acc = acc + (if ok then 1 else 0) }
    """.trimIndent()

    @Test
    fun `keeps exactly the entries the predicate keeps, Int keys`() {
        assertEquals(1000L, run("""
            let main = {} -> do
              let m = build { i = 0, n = 1000, m = map::empty {} }
              let f = map::filter { m = m, p = { k, v } -> (v * 3) % 5 < 2 }
              check { i = 0, n = 1000, f = f, acc = 0 }
            main {}
        """))
    }

    @Test
    fun `the predicate's parameters in the other order`() {
        assertEquals(1000L, run("""
            let main = {} -> do
              let m = build { i = 0, n = 1000, m = map::empty {} }
              let f = map::filter { m = m, p = { v, k } -> (k / 7 * 3) % 5 < 2 && v == k / 7 }
              check { i = 0, n = 1000, f = f, acc = 0 }
            main {}
        """))
    }

    @Test
    fun `a predicate with a capture`() {
        assertEquals(1000L, run("""
            let main = {} -> do
              let m = build { i = 0, n = 1000, m = map::empty {} }
              let lim = 2
              let f = map::filter { m = m, p = { k, v } -> (v * 3) % 5 < lim }
              check { i = 0, n = 1000, f = f, acc = 0 }
            main {}
        """))
    }

    @Test
    fun `the size is the number kept`() {
        assertEquals((0 until 1000).count { (it * 3) % 5 < 2 }.toLong(), run("""
            let main = {} -> do
              let m = build { i = 0, n = 1000, m = map::empty {} }
              map::size { m = map::filter { m = m, p = { k, v } -> (v * 3) % 5 < 2 } }
            main {}
        """))
    }

    @Test
    fun `String keys take the general path and keep the same entries`() {
        assertEquals(300L, run("""
            let sbuild = { i, n, m } -> if i >= n then m else sbuild { i = i + 1, n = n, m = map::insert { m = m, k = "k${'$'}(int::to_str { n = i })", v = i } }
            let scheck = { i, n, f, acc } -> if i >= n then acc
              else do
                let got = option::get_or { opt = map::get { m = f, k = "k${'$'}(int::to_str { n = i })" }, def = 0 - 1 }
                let ok = if i % 3 == 0 then got == i else got == 0 - 1
                scheck { i = i + 1, n = n, f = f, acc = acc + (if ok then 1 else 0) }
            let main = {} -> do
              let m = sbuild { i = 0, n = 300, m = map::empty {} }
              scheck { i = 0, n = 300, f = map::filter { m = m, p = { k, v } -> v % 3 == 0 }, acc = 0 }
            main {}
        """))
    }

    @Test
    fun `nothing kept, everything kept, and an empty map`() {
        assertEquals(1000L + 0L * 1000 + 0L, run("""
            let main = {} -> do
              let m = build { i = 0, n = 1000, m = map::empty {} }
              let none = map::size { m = map::filter { m = m, p = { k, v } -> v < 0 } }
              let all = map::size { m = map::filter { m = m, p = { k, v } -> v >= 0 } }
              let e = map::size { m = map::filter { m = map::filter { m = m, p = { k, v } -> v < 0 }, p = { k, v } -> True } }
              all + none * 1000 + e
            main {}
        """))
    }
}
