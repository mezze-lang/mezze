package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * `Nat` arithmetic that leaves range FAILS, the way `Int`'s does (S-6).
 *
 * `Nat` is an erased newtype over `Int`, so it is a 64-bit signed long at runtime.
 * `Int`'s primitives were guarded long ago; the `Nat` twins were not, so
 * `max_nat + 1n` WRAPPED to a negative long and the program carried on holding a
 * "natural number" below zero — `Nat.(-3591848752957120200)`. That breaks the one
 * promise the type makes. `/ 0n` and `% 0n` leaked a host `ArithmeticException`
 * instead of the guest division-by-zero error `Int` gives.
 *
 * Found by `mez sample` on `{ n: Nat } -> n * 2n`: Nat's generator draws large
 * values on purpose.
 */
class NatOverflowTest {

    private val max = "9223372036854775807n"

    private fun failure(source: String): String =
        runCatching { MezzeTestHelper.run(source) }.exceptionOrNull()?.message
            ?: "<returned a value instead of failing>"

    private fun assertFails(label: String, source: String, vararg expected: String) {
        val message = failure(source)
        assertTrue(
            expected.all { it in message },
            "$label: expected a guest error containing ${expected.toList()}, got: $message",
        )
        assertTrue(
            "ArithmeticException" !in message,
            "$label: a host exception leaked instead of the guest error: $message",
        )
    }

    /** The exact value through `nat::to_str` — a Long or a BigInteger alike. */
    private fun assertGrows(label: String, body: String, expected: String, prelude: String = "") {
        val r = runCatching { MezzeTestHelper.run("use std::nat\nuse std::math::core\n$prelude\nstd::nat::to_str { n = $body }") }
        assertTrue(r.isSuccess, "$label: expected $expected, got a failure: ${r.exceptionOrNull()?.message}")
        org.junit.jupiter.api.Assertions.assertEquals(expected, r.getOrNull(), label)
    }

    // THE GROWING Int (2026-12-21) covers Nat too: a Nat past 64 bits GROWS. Until then these were errors.

    @Test
    fun `addition past the maximum grows`() =
        assertGrows("max + 1", "$max + 1n", "9223372036854775808")

    @Test
    fun `multiplication past the maximum grows`() =
        assertGrows("max * 2", "$max * 2n", "18446744073709551614")

    @Test
    fun `pow past the maximum grows`() =
        assertGrows("2^100", "std::math::core::pow_nat { base = 2n, exp = 100n }", "1267650600228229401496703205376")

    /**
     * The largest power that FITS must not fail. `pow` squared the base once more
     * after the last exponent bit, so 2^62 overflowed computing an unused 2^64.
     */
    @Test
    fun `the largest fitting power succeeds`() =
        org.junit.jupiter.api.Assertions.assertEquals(
            4611686018427387904L,
            MezzeTestHelper.run("use std::math::core\nuse std::nat\nstd::nat::to_int { n = std::math::core::pow_nat { base = 2n, exp = 62n } }"),
        )

    /** Through a function, so the operands are runtime values — the shape sample found. */
    @Test
    fun `growth through a function`() =
        assertGrows("double", "double { n = $max }", "18446744073709551614",
            prelude = "let double: { n: Nat } -> Nat = { n } -> n * 2n")

    /** Every Nat route grows alike, and back through `to_int` and the comparisons. */
    @Test
    fun `nat routes grow alike`() {
        assertGrows("max", "std::nat::max { l = $max + 3n, r = 1n }", "9223372036854775810")
        org.junit.jupiter.api.Assertions.assertEquals(true, MezzeTestHelper.run(
            "use std::nat\nstd::nat::to_int { n = $max + 1n } > 9223372036854775807 && $max + 1n > $max"))
    }

    @Test
    fun `a Nat literal past 64 bits is its exact value`() =
        assertGrows("literal", "99999999999999999999n", "99999999999999999999")

    @Test
    fun `division by zero is the guest error`() =
        assertFails("1 / 0", "let z: { n: Nat } -> Nat = { n } -> 1n / n\nz { n = 0n }", "Division")

    @Test
    fun `modulo by zero is the guest error`() =
        assertFails("1 % 0", "let z: { n: Nat } -> Nat = { n } -> 1n % n\nz { n = 0n }", "Modulo")
}
