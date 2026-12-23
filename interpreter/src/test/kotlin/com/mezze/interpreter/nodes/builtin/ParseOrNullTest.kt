package com.mezze.interpreter.nodes.builtin

import com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * The exception-free parsers must answer exactly what the JDK parse they replaced answered
 * (`Long.parseLong` / `Double.parseDouble` of the trimmed string, null where it threw).
 */
class ParseOrNullTest {

    private fun refLong(s: String): Long? = try { java.lang.Long.parseLong(s.trim()) } catch (_: NumberFormatException) { null }
    private fun refDouble(s: String): Double? = try { java.lang.Double.parseDouble(s.trim()) } catch (_: NumberFormatException) { null }

    @Test
    fun `long edge cases`() {
        val cases = listOf("", " ", "+", "-", "0", "-0", "+7", " 42 ", "\t-17\n", "007", "12a", "a12", "1 2", "--1", "+-1",
            "9223372036854775807", "9223372036854775808", "-9223372036854775808", "-9223372036854775809",
            "99999999999999999999", "١٢٣", "-١٢", "１２", "1_000", "0x10", "1e3", "1.0")
        for (s in cases) assertEquals(refLong(s), PrimitiveNatives.parseLongOrNull(s), "'$s'")
    }

    @Test
    fun `double edge cases`() {
        val cases = listOf("", " ", "+", "-", "0", "1.5", "-1.5", ".5", "5.", "1e3", "1E-3", "-Infinity", "Infinity", "NaN", "+NaN",
            "0x1p3", "1.0d", "2f", " 3.25 ", "abc", "x12", "e5", "1e", "1.2.3", "--1", "In", "Nope", "١٢")
        for (s in cases) assertEquals(refDouble(s), PrimitiveNatives.parseDoubleOrNull(s), "'$s'")
    }

    @Test
    fun `random strings agree with the JDK`() {
        val rnd = Random(7)
        val pool = "0123456789+- .eExXpPaAfFdDINnity9٣"
        repeat(20000) {
            val s = buildString { repeat(rnd.nextInt(0, 22)) { append(pool[rnd.nextInt(pool.length)]) } }
            assertEquals(refLong(s), PrimitiveNatives.parseLongOrNull(s), "long '$s'")
            assertEquals(refDouble(s), PrimitiveNatives.parseDoubleOrNull(s), "double '$s'")
        }
    }
}
