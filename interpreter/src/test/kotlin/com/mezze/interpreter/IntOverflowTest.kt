package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * `Int` arithmetic that leaves 64-bit range GROWS (USER 2026-12-21: the growing Int, like Haskell's
 * `Integer`). Until that day it FAILED here, with a guest error — S-6 — and before S-6 it widened to a Double.
 *
 * ## What the tests here are actually for
 *
 * The three invariants S-6 pinned survive the change of rule:
 *
 *  - the result is not a widened Double: it is the EXACT integer, compared digit for digit;
 *  - nothing leaks a host exception (no `ClassCastException` from a `(Long)` cast meeting a big value);
 *  - every ROUTE agrees. `a + b` reaches the primitive by several paths — the inline node, the scalar-ABI
 *    native op, the typed handler, the record-ABI entry — and once they disagreed (`+` widened on one, wrapped
 *    on another). They must now all GROW, to the same value.
 *
 * Division by zero is the one arithmetic error left, and still fails as a guest error.
 */
class IntOverflowTest {

    private val max = "9223372036854775807"
    private val min = "0 - 9223372036854775807 - 1"

    private fun failure(source: String): String =
        runCatching { MezzeTestHelper.run(source) }.exceptionOrNull()?.message
            ?: "<returned a value instead of failing>"

    /** The exact value, as its decimal digits — a Long or a BigInteger alike; never a Double. */
    private fun assertGrows(label: String, source: String, expected: String) {
        val result = runCatching { MezzeTestHelper.run(source) }
        val err = result.exceptionOrNull()
        assertTrue(err == null, "$label: expected $expected, got a failure: ${err?.message}")
        val v = result.getOrNull()
        assertTrue(v !is Double, "$label: widened to a Double — the S-6 unsoundness is back: $v")
        assertEquals(expected, v.toString(), label)
    }

    @Test
    fun `addition past the maximum grows`() =
        assertGrows("max + 1", "$max + 1", "9223372036854775808")

    @Test
    fun `multiplication past the maximum grows`() =
        assertGrows("max * 2", "$max * 2", "18446744073709551614")

    @Test
    fun `subtraction past the minimum grows`() =
        assertGrows("min - 1", "($min) - 1", "-9223372036854775809")

    /** `pow` leaked a host `ArithmeticException` once, then failed as a guest error; now it grows. */
    @Test
    fun `power past the maximum grows`() =
        assertGrows("2^63", "use std::math::core\nstd::math::core::pow_int { base = 2, exp = 63 }", "9223372036854775808")

    /**
     * The largest power that FITS must not fail: `pow` squared the base once more
     * after the last exponent bit, so 2^62 overflowed computing an unused 2^64.
     */
    @Test
    fun `the largest fitting power succeeds`() =
        assertEquals(
            4611686018427387904L,
            MezzeTestHelper.run("use std::math::core\nstd::math::core::pow_int { base = 2, exp = 62 }"),
        )

    /** The one unary case: the minimum has no positive counterpart — it grows to 2^63. */
    @Test
    fun `negating the minimum grows`() =
        assertGrows("negate min", "0 - ($min)", "9223372036854775808")

    /**
     * Through a FUNCTION, so the operands are runtime values rather than literals a
     * constant-folder might reach first. This is the shape `mez sample` produced.
     */
    @Test
    fun `growth through a function call`() {
        assertGrows(
            "a function's own arithmetic",
            """
            let total: { quantity: Int, unit_price: Int } -> Int = { quantity, unit_price } ->
              quantity * unit_price

            total { quantity = $max, unit_price = 3 }
            """.trimIndent(),
            "27670116110564327421",
        )
    }

    /** Every route grows to the SAME value: the inline `+` and the native forms of the op. */
    @Test
    fun `every route grows alike`() {
        assertGrows("inline +", "$max + $max", "18446744073709551614")
        assertGrows("int::add", "use std::int\nint::add { l = $max, r = $max }", "18446744073709551614")
        assertGrows("int::multiply", "use std::int\nint::multiply { l = $max, r = 2 }", "18446744073709551614")
    }

    /**
     * In-range arithmetic is untouched and EXACT. Asserting values, not just
     * "returned": a wrapping or widening implementation would also return something.
     */
    @Test
    fun `arithmetic inside the range is exact`() {
        assertEquals(12L, MezzeTestHelper.run("3 * 4"))
        assertEquals(7L, MezzeTestHelper.run("3 + 4"))
        assertEquals(-1L, MezzeTestHelper.run("3 - 4"))
        // Right up to the boundary, which must NOT trip the guard.
        assertEquals(9223372036854775807L, MezzeTestHelper.run("$max + 0"))
        assertEquals(9223372036854775806L, MezzeTestHelper.run("$max - 1"))
    }

    /**
     * Division by zero still fails its own way. Included because the two are the same
     * KIND of situation — an operation with no answer in the type — and the point of
     * this change is that they now fail alike; if one regressed to a host exception
     * the other probably would too.
     */
    @Test
    fun `division by zero still fails as a guest error`() {
        val message = failure("1 / 0")
        assertTrue("by zero" in message, "expected a divide-by-zero guest error: $message")
        assertTrue("ClassCastException" !in message, "host failure leaked: $message")
    }
}
