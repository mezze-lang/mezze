package com.mezze.language.formatter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TrailingCommentTest {
    private val formatter = Formatter()

    /** A `match` ends where the next line starts, and the comment there was taken to trail its last arm. */
    @Test fun `a comment on its own line after a match is not indented`() {
        val source = """
            let main = {} -> match 1 is
              1 -> "a"
              _ -> "b"

            # first
            # second
        """.trimIndent() + "\n"

        val formatted = formatter.format(source)

        assertEquals(listOf("# first", "# second"), formatted.lines().filter { "#" in it }, formatted)
        assertEquals(formatted, formatter.format(formatted))
    }

    @Test fun `a comment written after code stays on that line`() {
        val source = "let a = 1  # why\n"
        assertEquals(source, formatter.format(source))
    }
}

class LetNamedTypeRowFormatTest {
    private val formatter = Formatter()

    @Test fun `a row written after a name at a let stays where it was written`() {
        val source = "type T = {} -> Int\n\nlet f: T <Db, Log> = {} -> 1\n"
        assertEquals(source, formatter.format(source))
    }
}
