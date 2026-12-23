package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * THE GROWING Int in the two places that held an Int in a `long` field (2026-12-21): a Frac's numerator and
 * denominator, and the mutable Int cell. Frac multiplied its parts with NO overflow check — a silent wrong
 * answer in the type meant for exact arithmetic — and the cell wrapped. Both now grow. Expected values
 * computed with Python's `fractions` / `int`.
 */
class GrowingFracMutTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private val max = "9223372036854775807"

    private fun frac(body: String): Any =
        MezzeTestHelper.run("use std::frac\nuse std::int\n\nlet a = frac::make { numerator = $max, denominator = 3 }\nlet b = frac::make { numerator = $max, denominator = 7 }\n\n$body\n")

    @Test fun `a Frac product past 64 bits is exact`() =
        assertEquals("12152941675747802263913843969176071607/3", frac("frac::to_str { n = frac::multiply { l = a, r = b } }"))

    @Test fun `a Frac sum past 64 bits is exact`() =
        assertEquals("13176245766935394010/3", frac("frac::to_str { n = frac::add { l = a, r = b } }"))

    @Test fun `Frac comparison past 64 bits`() =
        assertEquals(true, frac("frac::greater_than { l = frac::multiply { l = a, r = b }, r = frac::add { l = a, r = b } }"))

    @Test fun `the numerator of a grown Frac`() =
        assertEquals("12152941675747802263913843969176071607",
            frac("int::to_str { n = frac::numerator { n = frac::multiply { l = a, r = b } } }"))

    @Test fun `a grown Int to Frac and back`() =
        assertEquals("9223372036854775808", frac("int::to_str { n = frac::numerator { n = frac::from_int { n = $max + 1 } } }"))

    // ── a Frac literal whose parts are past 64 bits ──

    @Test fun `a Frac literal past 64 bits is exact`() =
        assertEquals("-10000000000000000000000000/7", frac("frac::to_str { n = -10000000000000000000000000//7 }"))

    @Test fun `a big Frac literal reduces`() =
        assertEquals("100", frac("frac::to_str { n = 1000000000000000000000000000000//10000000000000000000000000000 }"))

    @Test fun `big Frac literal arithmetic`() =
        assertEquals("10000000000000000000000000", frac("frac::to_str { n = frac::multiply { l = 10000000000000000000000000//3, r = 3//1 } }"))

    @Test fun `Frac division by zero is still the error`() {
        val r = runCatching { frac("frac::divide { l = a, r = frac::from_int { n = 0 } }") }
        kotlin.test.assertTrue(r.isFailure, "expected the division-by-zero error")
    }

    private fun mut(imports: String, body: String): Any =
        MezzeTestHelper.run(
            "use std::effects::mutation::{LocalMut, $imports}\nuse std::int\n\n" +
                body.trimIndent() + "\n\nmain {}\n",
        )

    @Test fun `a mutable Int incremented past int_max grows`() =
        assertEquals("9223372036854775812", mut("int_to_mut, read_int, incr", """
            let main = {} -> perform LocalMut in do
              let c = int_to_mut { n = $max }
              incr { n = c, delta = 5 }
              int::to_str { n = read_int { n = c } }
        """))

    @Test fun `a grown mutable Int keeps growing and comes back`() =
        assertEquals("13835058055282163718", mut("int_to_mut, read_int, incr, mul_int, div_int", """
            let main = {} -> perform LocalMut in do
              let c = int_to_mut { n = $max }
              incr { n = c, delta = 5 }
              mul_int { n = c, factor = 3 }
              div_int { n = c, divisor = 2 }
              int::to_str { n = read_int { n = c } }
        """))

    @Test fun `a mutable Int made from a grown Int`() =
        assertEquals("9223372036854775808", mut("int_to_mut, int_to_immut", """
            let main = {} -> perform LocalMut in do
              let c = int_to_mut { n = $max + 1 }
              int::to_str { n = int_to_immut { n = c } }
        """))

    @Test fun `a mutable Int that grew and shrank reads as a small Int again`() =
        assertEquals(7L, mut("int_to_mut, read_int, incr, decr", """
            let main = {} -> perform LocalMut in do
              let c = int_to_mut { n = $max }
              incr { n = c, delta = 10 }
              decr { n = c, delta = $max }
              decr { n = c, delta = 3 }
              read_int { n = c }
        """))

    @Test fun `compare and swap on grown values`() =
        assertEquals("9223372036854775810", mut("int_to_mut, read_int, compare_and_swap", """
            let main = {} -> perform LocalMut in do
              let c = int_to_mut { n = $max + 1 }
              let swapped = compare_and_swap { n = c, expected = $max + 1, new_val = $max + 3 }
              let missed = compare_and_swap { n = c, expected = $max, new_val = 0 }
              "$(int::to_str { n = read_int { n = c } })$(if swapped && missed == False then "" else " WRONG")"
        """))
}
