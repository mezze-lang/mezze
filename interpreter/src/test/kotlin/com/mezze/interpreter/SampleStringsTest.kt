package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A sampled table is only worth reading if a function that mishandles `&`, `<` or a quote can be caught by it. At the default
 * size the string generator drew only a fixed set of plain words, so `mez sample escape` could not show an escape function
 * that never touches `<`; the hostile strings came in only from `--size=50`.
 */
class SampleStringsTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        com.mezze.language.typechecker.TypeChecker.clearCache()
    }

    private fun draws(seed: Int, size: Int): String = MezzeTestHelper.run("""
        use std::effects::sample::{ SeededSampleWith, default_config }
        use std::abilities::arbitrary::{ Arbitrary, arbitrary }
        use std::collections::seq
        use std::str

        perform SeededSampleWith { seed = $seed, config = { ...default_config, size = ${size}n } } in do
          let xs = seq::map { xs = seq::range { start = 0, end = 120 }, f = { x } -> do
            let s: Str = arbitrary {}
            s }
          str::join { strings = xs, separator = "|" }
    """.trimIndent()) as String

    @Test
    fun `strings at the default size include markup and an ampersand`() {
        val all = draws(seed = 11, size = 5)
        assertTrue("&" in all, "no string with an ampersand in 120 draws: $all")
        assertTrue("<" in all, "no string with markup in 120 draws: $all")
    }

    @Test
    fun `the plain words are still most of what is drawn`() {
        val parts = draws(seed = 11, size = 5).split("|")
        val plain = parts.count { p -> p.isEmpty() || p.all { it.isLetter() } }
        assertTrue(plain * 100 / parts.size >= 70, "only $plain of ${parts.size} draws are plain words: $parts")
    }
}
