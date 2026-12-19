package com.mezze.interpreter.stdlib

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Building a map from entries keeps the LAST value of a repeated key, and every key.
 *
 * Since 2026-12-19 `list::to_map`, `seq::to_map`, `deque::to_map`, `map::from_list`, `map::of`
 * and their custom-hash forms build in one pass (`MapNatives.buildMap`: the trie builder, or an
 * in-place table under a key's own `Hash`/`Eq`) instead of a persistent put per entry. The put
 * chain's rule for duplicates is the thing a bulk build could get wrong, so the input here
 * repeats every key four times, past the small flat storage, and the expectation is computed
 * from that rule: key k (0..49) last seen at i = 150 + k.
 */
class MapBulkBuildTest {
    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    // Key k keeps v = 150 + k (its last occurrence); a first-wins build would give v = k.
    private val expected = (0 until 50).sumOf { 150L + it }

    private fun run(build: String): Any = MezzeTestHelper.run("""
        use std::collections::seq
        use std::collections::list
        use std::collections::deque
        use std::collections::map
        let main = {} -> do
          let entries = seq::map { xs = seq::range { start = 0, end = 200 }, f = { x } -> { k = x % 50, v = x } }
          let m = $build
          map::sum_values { m = m } + map::size { m = m } * 1000000000
        main {}
    """.trimIndent())

    @Test
    fun `seq to_map`() = assertEquals(50L * 1_000_000_000 + expected, run("seq::to_map { xs = entries }"))

    @Test
    fun `list to_map`() = assertEquals(50L * 1_000_000_000 + expected, run("list::to_map { xs = list::from_seq { xs = entries } }"))

    @Test
    fun `map from_list`() = assertEquals(50L * 1_000_000_000 + expected, run("map::from_list { xs = list::from_seq { xs = entries } }"))

    @Test
    fun `map of`() = assertEquals(50L * 1_000_000_000 + expected, run("map::of { of = entries }"))

    @Test
    fun `deque to_map`() = assertEquals(50L * 1_000_000_000 + expected, run("deque::to_map { d = deque::from_seq { xs = entries } }"))
}
