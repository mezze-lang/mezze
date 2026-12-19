package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `map::map_values` with a literal, capture-free mapper is a mapped copy of the map's
 * values (a fused loop) followed by one rebuild that shares the keys, instead of a
 * callback per trie entry.
 *
 * What could go wrong is a value landing on another key — the copy and the rebuild must
 * walk the trie in the same order — so every check reads values back BY KEY.
 */
class MapValuesFusionTest {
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
            "use std::collections::seq\nuse std::collections::map\nuse std::option\nuse std::int\n\n${body.trimIndent()}",
        )

    /** A value test cannot tell which path ran. */
    private fun assertFused() =
        assertTrue(emitted.any { it.startsWith("Fused") }, "map_values did not take the fused route; emitted: $emitted")

    private val build = """
        let build = { i, n, m } -> if i >= n then m else build { i = i + 1, n = n, m = map::insert { m = m, k = i * 7, v = i } }
        let check = { i, n, m, acc } -> if i >= n then acc
          else check { i = i + 1, n = n, m = m, acc = acc + (if option::get_or { opt = map::get { m = m, k = i * 7 }, def = 0 - 1 } == i * 10 + 3 then 1 else 0) }
    """.trimIndent()

    @Test
    fun `every key gets its own mapped value`() {
        // v = i for key 7i; mapped to 10v + 3; all 500 must read back right, by key
        assertEquals(
            500L,
            run(
                """
                $build
                let main = {} -> do
                  let m = build { i = 0, n = 500, m = map::empty {} }
                  let m2 = map::map_values { m = m, f = { val } -> val * 10 + 3 }
                  check { i = 0, n = 500, m = m2, acc = 0 }
                main {}
                """,
            ),
        )
        assertFused()
    }

    @Test
    fun `the original map is untouched and the size is kept`() {
        assertEquals(
            3004L,
            run(
                """
                $build
                let main = {} -> do
                  let m = build { i = 0, n = 300, m = map::empty {} }
                  let m2 = map::map_values { m = m, f = { val } -> val + 1000 }
                  map::size { m = m2 } * 10 + option::get_or { opt = map::get { m = m, k = 28 }, def = 0 - 1 }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a mapper that changes the value type`() {
        assertEquals(
            "v42",
            run(
                """
                $build
                let main = {} -> do
                  let m = build { i = 0, n = 100, m = map::empty {} }
                  let m2 = map::map_values { m = m, f = { val } -> "v$(int::to_str { n = val })" }
                  option::get_or { opt = map::get { m = m2, k = 42 * 7 }, def = "missing" }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a mapper that captures, an empty map and string keys`() {
        assertEquals(
            1070L,
            run(
                """
                let scaled = { m, by } -> map::map_values { m = m, f = { val } -> val * by }
                let main = {} -> do
                  let m = map::insert { m = map::insert { m = map::empty {}, k = "a", v = 3 }, k = "bb", v = 4 }
                  let e = map::remove { m = map::insert { m = map::empty {}, k = 1, v = 1 }, k = 1 }
                  let m2 = scaled { m = m, by = 10 }
                  let e2 = map::map_values { m = e, f = { val } -> val + 1 }
                  let a = option::get_or { opt = map::get { m = m2, k = "a" }, def = 0 }
                  let b = option::get_or { opt = map::get { m = m2, k = "bb" }, def = 0 }
                  (a + b) * 15 + 20 + map::size { m = e2 }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `values that were not Ints, and string keys with a literal mapper`() {
        assertEquals(
            1133L,
            run(
                """
                let main = {} -> do
                  let m = map::insert { m = map::insert { m = map::empty {}, k = 1, v = { n = 10 } }, k = 2, v = { n = 20 } }
                  let m2 = map::map_values { m = m, f = { val } -> val.n + 1 }
                  let s = map::insert { m = map::insert { m = map::empty {}, k = "a", v = 5 }, k = "bb", v = 6 }
                  let s2 = map::map_values { m = s, f = { val } -> val * 100 }
                  option::get_or { opt = map::get { m = m2, k = 1 }, def = 0 } + option::get_or { opt = map::get { m = m2, k = 2 }, def = 0 } + 1 + option::get_or { opt = map::get { m = s2, k = "a" }, def = 0 } + option::get_or { opt = map::get { m = s2, k = "bb" }, def = 0 }
                main {}
                """,
            ),
        )
    }

    @Test
    fun `a mapper whose parameter has another name is not possible, but val in a block is`() {
        // a mapper with a let: called from the loop
        assertEquals(
            7L,
            run(
                """
                let main = {} -> do
                  let m = map::insert { m = map::empty {}, k = 9, v = 3 }
                  let m2 = map::map_values { m = m, f = { val } -> do
                    let d = val * 2
                    d + 1 }
                  option::get_or { opt = map::get { m = m2, k = 9 }, def = 0 }
                main {}
                """,
            ),
        )
    }

    /**
     * An EMPTIED map: its values are an empty sequence that is not long-backed, which
     * sent the fused loop to the long pipeline's fallback — and that fallback had no
     * case for a materialising sink, returning the untouched accumulator (a Long) where
     * a sequence was expected. Fixed in `FusedLongPipeline.doFallback`.
     */
    @Test
    fun `an emptied map`() {
        assertEquals(
            0L,
            run(
                """
                let main = {} -> do
                  let e = map::remove { m = map::insert { m = map::empty {}, k = 1, v = 1 }, k = 1 }
                  let e2 = map::map_values { m = e, f = { val } -> val + 1 }
                  map::size { m = e2 }
                main {}
                """,
            ),
        )
    }
}
