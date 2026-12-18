package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `map::fold` with a real callback runs as a compiled loop over the map's keys and
 * values copied out, the folder called with the accumulator, a key and its value.
 *
 * The native fold cost ~21 000 ps/elem (`bench/cases/collfold` k36). What could go
 * wrong here is PAIRING — a key handed over with another key's value — and ORDER
 * against the map's own walk, so every body below depends on which value belongs to
 * which key, and one is order-sensitive and compared with the same fold over
 * `map::to_seq`.
 */
class MapFoldFusionTest {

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

    /**
     * THE ROUTE IS TAKEN. The first version of this change put its check behind a
     * guard that excludes maps; all seven value tests passed — against the native
     * fold — while the bench did not move. A value test cannot tell which path ran.
     */
    private fun assertFused() =
        assertTrue(emitted.any { it.startsWith("Fused") }, "the map fold did not fuse; emitted: $emitted")

    private fun run(body: String): Any =
        MezzeTestHelper.run(
            "use std::collections::seq\nuse std::collections::map\nuse std::collections::iter\n\n${body.trimIndent()}",
        )

    private val build = """
        let build = { i, n, m } -> if i >= n then m else build { i = i + 1, n = n, m = map::insert { m = m, k = i, v = i * 3 + 1 } }
    """.trimIndent()

    @Test
    fun `a fold that pairs each key with its own value`() {
        // sum of k * v for k in 0..199, v = 3k + 1
        var want = 0L
        for (k in 0L until 200L) want += k * (3 * k + 1)
        assertEquals(
            want,
            run(
                """
                $build
                let main = {} -> do
                  let m = build { i = 0, n = 200, m = map::empty {} }
                  map::fold { m = m, init = 0, f = { acc, k, v } -> acc + k * v }
                main {}
                """,
            ),
        )
        assertFused()
    }

    @Test
    fun `a fold with a non-zero init over values only`() {
        // 1 + sum of (3k + 1) for k in 0..99 = 1 + 3 * 4950 + 100
        assertEquals(
            1L + 3 * 4950 + 100,
            run(
                """
                $build
                let main = {} -> do
                  let m = build { i = 0, n = 100, m = map::empty {} }
                  map::fold { m = m, init = 1, f = { acc, k, v } -> acc + v }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `an order-sensitive fold agrees with the same fold over to_seq`() {
        assertEquals(
            0L,
            run(
                """
                $build
                let main = {} -> do
                  let m = build { i = 0, n = 300, m = map::empty {} }
                  let a = map::fold { m = m, init = 7, f = { acc, k, v } -> (acc * 31 + k * 5 + v) % 1000003 }
                  let es = map::to_seq { m = m }
                  let b = seq::fold { xs = es, init = 7, f = { acc, x } -> (acc * 31 + x.k * 5 + x.v) % 1000003 }
                  a - b
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a small map and an empty one`() {
        assertEquals(
            1042L,
            run(
                """
                let main = {} -> do
                  let m = map::insert { m = map::insert { m = map::empty {}, k = 4, v = 10 }, k = 5, v = 20 }
                  let e = map::remove { m = map::insert { m = map::empty {}, k = 1, v = 1 }, k = 1 }
                  let a = map::fold { m = m, init = 0, f = { acc, k, v } -> acc + k + v + 1 }
                  let b = map::fold { m = e, init = 1000, f = { acc, k, v } -> acc + k + v }
                  a + b + 1
                main {}
                """,
            ),
        )
    }

    @Test
    fun `string keys and string values`() {
        assertEquals(
            9L,
            run(
                """
                use std::str
                let main = {} -> do
                  let m = map::insert { m = map::insert { m = map::empty {}, k = "ab", v = "xyz" }, k = "c", v = "pqr" }
                  map::fold { m = m, init = 0, f = { acc, k, v } -> acc + str::size { s = k } + str::size { s = v } }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a folder that captures`() {
        // sum of v * scale for 50 entries, v = 3k + 1, scale = 2
        assertEquals(
            2L * (3 * 1225 + 50),
            run(
                """
                $build
                let scaled = { m, scale } -> map::fold { m = m, init = 0, f = { acc, k, v } -> acc + v * scale }
                let main = {} -> scaled { m = build { i = 0, n = 50, m = map::empty {} }, scale = 2 }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `mixed value types in one map`() {
        // Int-keyed map whose values are records: the trie node is boxed there.
        assertEquals(
            60L,
            run(
                """
                let main = {} -> do
                  let m = map::insert { m = map::insert { m = map::insert { m = map::empty {}, k = 1, v = { n = 10 } }, k = 2, v = { n = 20 } }, k = 3, v = { n = 30 } }
                  map::fold { m = m, init = 0, f = { acc, k, v } -> acc + v.n }
                main {}
                """,
            ),
        )
    }

    // ── map::count — the same loop, with a `{ k, v }` predicate ──

    @Test
    fun `count pairs each key with its own value, in either parameter order`() {
        // v = 3k + 1 for k in 0..199. v - k * 3 == 1 holds for every pair only if the
        // pairing is right; k * 2 < v - 100 holds for k > 99, i.e. 100 of them.
        for (params in listOf("k, v", "v, k")) {
            emitted.clear()
            assertEquals(
                200100L,
                run(
                    """
                    $build
                    let main = {} -> do
                      let m = build { i = 0, n = 200, m = map::empty {} }
                      let a = map::count { m = m, p = { $params } -> v - k * 3 == 1 }
                      let b = map::count { m = m, p = { $params } -> k * 2 < v - 100 }
                      a * 1000 + b
                    main {}
                    """,
                ),
                "map::count with { $params }",
            )
            assertFused()
        }
    }

    @Test
    fun `count over a small map, an empty one and string keys`() {
        assertEquals(
            201L,
            run(
                """
                use std::str
                let main = {} -> do
                  let m = map::insert { m = map::insert { m = map::insert { m = map::empty {}, k = 1, v = 10 }, k = 2, v = 20 }, k = 3, v = 1 }
                  let e = map::remove { m = map::insert { m = map::empty {}, k = 1, v = 1 }, k = 1 }
                  let s = map::insert { m = map::insert { m = map::empty {}, k = "ab", v = "xyz" }, k = "abcd", v = "p" }
                  let a = map::count { m = m, p = { k, v } -> v > k }
                  let b = map::count { m = e, p = { k, v } -> v > k }
                  let c = map::count { m = s, p = { k, v } -> str::size { s = k } > str::size { s = v } }
                  a * 100 + b * 10 + c
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a count whose predicate captures`() {
        // The closure is built once before the loop and called with each pair.
        assertEquals(
            50L,
            run(
                """
                $build
                let above = { m, lo } -> map::count { m = m, p = { k, v } -> k >= lo }
                let main = {} -> above { m = build { i = 0, n = 100, m = map::empty {} }, lo = 50 }
                main {}
                """,
            ),
        )
        assertFused()
    }
}
