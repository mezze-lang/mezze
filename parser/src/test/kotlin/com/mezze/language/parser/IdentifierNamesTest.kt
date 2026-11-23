package com.mezze.language.parser

import com.mezze.language.parser.internal.Lexer
import com.mezze.language.parser.internal.TokenType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/** An identifier's text is one instance across everything lexed: trees keep names, and a project repeats them. */
class IdentifierNamesTest {

    private fun names(source: String): List<String> =
        Lexer(source).tokenize().filter { it.type == TokenType.IDENTIFIER }.map { it.text }

    @Test
    fun `the same name lexed twice, in two sources, is one string`() {
        val a = names("let zork_frob = { quux, 'tvar } -> quux")
        val b = names("pub let other = { quux } -> zork_frob { quux = quux }")
        assertEquals(listOf("zork_frob", "quux", "'tvar", "quux"), a)
        assertSame(a[0], b.first { it == "zork_frob" })
        assertSame(a[1], b.first { it == "quux" })
        assertSame(a[1], a[3])
        assertSame(a[2], names("type T 'tvar = 'tvar").first { it == "'tvar" })
    }
}
