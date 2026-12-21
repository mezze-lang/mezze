package com.mezze.interpreter

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/**
 * THE GROWING Int (USER 2026-12-21: "growing Int is great"): an Int is a long while it fits and a
 * BigInteger past it, like Haskell's Integer. Overflow is not an error any more; division or remainder by
 * zero is the only arithmetic error left. A result that fits is a long again (one representation per
 * value), so equality and comparison across the boundary hold.
 */
class GrowingIntTest {

    private fun eval(body: String): Any = MezzeTestHelper.run(
        """
        use std::int
        use std::float

        let int_max = 9223372036854775807
        let fact = { n } -> if n <= 1 then 1 else n * fact { n = n - 1 }
        let pow_loop = { b, e, acc } -> if e == 0 then acc else pow_loop { b = b, e = e - 1, acc = acc * b }

        """.trimIndent() + "\n" + body.trimIndent() + "\n"
    )

    @Test fun `addition past int_max grows`() =
        assertEquals("9223372036854775808", eval("int::to_str { n = int_max + 1 }"))

    @Test fun `factorial 25 is exact`() =
        assertEquals("15511210043330985984000000", eval("int::to_str { n = fact { n = 25 } }"))

    /** A tail-recursive loop runs in FusedLongTailLoop, whose flpOp WRAPPED (answered 0) before step 4. */
    @Test fun `two to the hundred by repeated multiplication`() =
        assertEquals("1267650600228229401496703205376", eval("int::to_str { n = pow_loop { b = 2, e = 100, acc = 1 } }"))

    @Test fun `subtraction below int_min grows`() =
        assertEquals("-9223372036854775810", eval("int::to_str { n = 0 - int_max - 3 }"))

    @Test fun `negating int_min grows`() =
        assertEquals("9223372036854775808", eval("int::to_str { n = (0 - int_max - 1).neg {} }"))

    @Test fun `int_min divided by minus one grows`() =
        assertEquals("9223372036854775808", eval("int::to_str { n = (0 - int_max - 1) / (0 - 1) }"))

    @Test fun `a big result that fits again is the same Int`() =
        assertEquals(true, eval("(int_max + 1) - 1 == int_max"))

    @Test fun `big values compare`() =
        assertEquals(true, eval("int_max + 1 > int_max && 0 - int_max - 2 < 0 - int_max"))

    @Test fun `big arithmetic mixes with small`() =
        assertEquals("2", eval("int::to_str { n = (fact { n = 30 } + 2) % 10 }"))

    @Test fun `division by zero is still the error`() {
        assertThrows<Throwable> { eval("int::to_str { n = (int_max + 1) / 0 }") }
    }

    // ── step 2: every Int route agrees (the natives, typed and record forms) ──

    @Test fun `abs of int_min grows`() =
        assertEquals("9223372036854775808", eval("int::to_str { n = int::abs { n = 0 - int_max - 1 } }"))

    @Test fun `pow past 64 bits`() =
        assertEquals("1267650600228229401496703205376", eval("int::to_str { n = int::pow { base = 2, exp = 100 } }"))

    @Test fun `native add of big operands`() =
        assertEquals("18446744073709551614", eval("int::to_str { n = int::add { l = int_max, r = int_max } }"))

    @Test fun `min max compare and parity on big values`() =
        assertEquals(true, eval("int::max { l = int_max + 5, r = 3 } == int_max + 5 && int::min { l = int_max + 5, r = 3 } == 3 && int::is_even { n = int_max + 1 }"))

    @Test fun `gcd of big values`() =
        assertEquals("4", eval("int::to_str { n = int::gcd { l = (int_max + 1) * 4, r = 12 } }"))

    @Test fun `a big Int to Float`() =
        assertEquals(true, eval("float::from_int { n = int::pow { base = 10, exp = 400 } } > float::from_int { n = int::pow { base = 10, exp = 300 } }"))

    @Test fun `a big Int is a Nat`() =
        assertEquals(true, eval("match int::to_nat { n = int_max + 1 } is\n  Some { ... } -> True\n  None -> False"))

    // ── literals: an Int literal past 64 bits is its exact value ──

    @Test fun `an Int literal past 64 bits`() =
        assertEquals("100000000000000000000", eval("int::to_str { n = 100000000000000000000 }"))

    @Test fun `a negative Int literal past 64 bits`() {
        assertEquals("-100000000000000000000", eval("int::to_str { n = 0 - 100000000000000000000 }"))
        assertEquals("-100000000000000000000", eval("int::to_str { n = -100000000000000000000 }"))
    }

    @Test fun `a long literal is exact digit for digit`() =
        assertEquals("123456789012345678901234567890123456789", eval("int::to_str { n = 123456789012345678901234567890123456789 }"))
}
