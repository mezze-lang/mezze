package com.mezze.language.parser

import com.mezze.language.parsedast.ParsedLetDecl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A span's end is its LAST character, inclusive and 1-based. A span that closed on
 * a newline (a `match` whose arms run to the end of the declaration) used to end
 * at "column 0" of the line after — no column at all, which `mez check --json`
 * printed as `endCol: 0` and the text renderer pointed below the code.
 */
class SpanEndTest {

    private val parser = MezzeParser()

    private fun valueLoc(src: String) =
        parser.parseParsedModule(src, "t.mz").decls.filterIsInstance<ParsedLetDecl>().first().value.loc

    @Test
    fun `a match running to the end of its declaration ends on its last line`() {
        val loc = valueLoc("let x: Int = match 1 is\n  1 -> \"a\"\n  _ -> \"b\"\n")
        assertEquals(listOf(1, 14, 3, 11), listOf(loc.startLine, loc.startCol, loc.endLine, loc.endCol))
    }

    @Test
    fun `a multi-line string ends at its closing quote`() {
        val loc = valueLoc("let s = \"ab\ncd\"\n")
        assertEquals(listOf(1, 9, 2, 3), listOf(loc.startLine, loc.startCol, loc.endLine, loc.endCol))
    }

    @Test
    fun `a one-line span ends at its last character`() {
        val loc = valueLoc("let s = \"é😀\"\n")
        // `"é😀"` is five UTF-16 code units: the quote, é, the emoji's two, the quote.
        assertEquals(listOf(1, 9, 1, 13), listOf(loc.startLine, loc.startCol, loc.endLine, loc.endCol))
    }
}
