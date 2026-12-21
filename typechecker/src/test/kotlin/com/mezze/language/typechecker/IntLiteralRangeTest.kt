package com.mezze.language.typechecker

import com.mezze.language.parsedast.ParsedIntLit
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedNatLit
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * #82 asked that a literal beyond 64 bits not leak a raw NumberFormatException; it became parse error P0125.
 * THE GROWING Int (2026-12-21) retires that error: a literal of any size parses, keeps its digits as written
 * (`big`, what the formatter prints), and still never leaks the Java exception.
 */
class IntLiteralRangeTest {

    private lateinit var parser: MezzeParser

    @BeforeEach
    fun setup() { parser = MezzeParser() }

    private fun valueOf(src: String) =
        (parser.parseParsedModule(src, "n.mz").decls.first() as ParsedLetDecl).value

    @Test
    fun `int literal one past Long MAX parses and keeps its digits`() {
        val lit = valueOf("let x = 9223372036854775808\nx") as ParsedIntLit
        assertEquals("9223372036854775808", lit.digits())
    }

    @Test
    fun `nat literal past 64 bits parses and keeps its digits`() {
        val lit = valueOf("let x = 99999999999999999999n\nx") as ParsedNatLit
        assertEquals("99999999999999999999", lit.digits())
    }

    @Test
    fun `a negative literal past 64 bits keeps its sign`() {
        val lit = valueOf("let x = -99999999999999999999\nx") as ParsedIntLit
        assertEquals("-99999999999999999999", lit.digits())
    }

    @Test
    fun `Long MAX itself is an ordinary literal`() {
        val lit = valueOf("let x = 9223372036854775807\nx") as ParsedIntLit
        assertNull(lit.big)
        assertEquals(Long.MAX_VALUE, lit.value)
    }

    @Test
    fun `ordinary int parses`() {
        assertEquals(42L, (valueOf("let x = 42\nx") as ParsedIntLit).value)
    }
}
