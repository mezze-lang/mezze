package com.mezze.language.parser

import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.diagnostics.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Every independent syntax error of a file, once each, where it is — and the declarations that
 * parsed, for the checker and the editor. Each error is `line:col+length code message` here: the
 * span a frontend underlines.
 */
class MultiErrorRecoveryTest {

    private fun recover(src: String) = MezzeParser().parseWithRecovery(src, "t.mz")

    private fun spans(src: String): List<String> = recover(src).errors.map { "${it.line}:${it.column}+${it.length} ${it.code.name.substringBefore('_')}" }

    private fun names(decls: List<ParsedDecl>) = decls.map {
        when (it) {
            is ParsedLetDecl -> it.variableName
            is ParsedTypeDecl -> it.name
            else -> it::class.simpleName
        }
    }

    @Test
    fun `two broken declarations give two errors and the good ones parse`() {
        val src = "let a = 1\n\nlet bad1 = if then else\n\nlet b = a + 1\n\nlet bad2 = (1 +)\n\nlet c = b\n"
        val r = recover(src)
        assertEquals(listOf("3:15+4 UNCATEGORIZED", "7:15+1 UNCATEGORIZED"), spans(src), r.errors.map { it.errorMessage }.toString())
        assertEquals(listOf("a", "b", "c"), names(r.module.decls))
    }

    @Test
    fun `a broken declaration between good ones of every kind`() {
        val src = "use std::int\n\ntype P = { x: Int }\n\nlet f = { a: Int } -> a *\n\neffect E where { op: {} -> Int }\n\nlet g = 2\n"
        val r = recover(src)
        assertEquals(listOf("5:25+1 UNCATEGORIZED"), spans(src))
        assertEquals("Expected expression after '*' operator", r.errors.single().errorMessage)
        assertEquals(4, r.module.decls.size, names(r.module.decls).toString())
    }

    @Test
    fun `an unclosed bracket is reported once, at the bracket`() {
        for ((open, close, value) in listOf(Triple("[", "]", "[1, 2,"), Triple("{", "}", "{ x = 1"), Triple("(", ")", "(1"))) {
            val src = "let a = 1\n\nlet b = $value\n\nlet c = 2\n\nlet d = 3\n"
            val r = recover(src)
            val e = r.errors.single()
            assertEquals(ErrorCode.P0140_UNCLOSED_DELIMITER, e.code, "$open: ${e.errorMessage}")
            assertEquals(3 to 9, e.line to e.column, open)
            assertEquals(1, e.length)
            assertTrue(e.hints.single().contains("at line 5, where the next declaration starts") && e.hints.single().contains("`$close`"), e.hints.toString())
            assertEquals(listOf("a", "c", "d"), names(r.module.decls), open)
        }
    }

    @Test
    fun `an unclosed bracket at the end of the file`() {
        val e = recover("let a = 1\nlet b = [1, 2,\n").errors.single()
        assertEquals(ErrorCode.P0140_UNCLOSED_DELIMITER, e.code)
        assertEquals(2 to 9, e.line to e.column)
        assertTrue(e.hints.single().contains("at the end of the file"), e.hints.toString())
    }

    @Test
    fun `an unclosed string swallowing the declarations below is cut where they start`() {
        val src = "let a = 1\n\nlet s = \"never closed\n\nlet b = 2\n\nlet c = \"fine\"\n"
        val r = recover(src)
        val e = r.errors.single()
        assertEquals(ErrorCode.P0001_UNTERMINATED_STRING, e.code)
        assertEquals(3 to 9, e.line to e.column)
        assertTrue(e.hints.any { "line 5" in it }, e.hints.toString())
        assertEquals(listOf("a", "b", "c"), names(r.module.decls))
    }

    @Test
    fun `an unclosed string that runs on to a later quote is cut too, with no cascade after it`() {
        // The string at line 3 closes at the first quote of line 6; the rest of line 6 then
        // lexes as code, `!` included, and its last quote is unterminated. All of it is the one
        // missing quote of line 3.
        val src = "let a = 1\n\nlet s = \"oops\n\nlet main = {} -> do\n  println { msg = \"Hello!\" }\n"
        val r = recover(src)
        assertEquals(listOf("3:9+1 P0001"), spans(src), r.errors.map { it.errorMessage }.toString())
        assertEquals(listOf("a", "main"), names(r.module.decls))
    }

    @Test
    fun `a multi-line string is not cut when its declaration has no error`() {
        val src = "let doc = \"first\nlet this is text\n\"\n\nlet bad = = 1\n"
        val r = recover(src)
        assertEquals(listOf("5:11+1 UNCATEGORIZED"), spans(src))
        assertEquals(listOf("doc"), names(r.module.decls))
    }

    @Test
    fun `an error in a do block points at the broken statement, not the one before`() {
        val src = "let f = { y: Int } -> do\n  let z = y * 2\n  let w = = 3\n  z\n\nlet g = 1\n"
        val r = recover(src)
        assertEquals(listOf("3:11+1 UNCATEGORIZED"), spans(src), r.errors.map { it.errorMessage }.toString())
        assertEquals(listOf("g"), names(r.module.decls))
    }

    @Test
    fun `every broken statement of a do block is reported`() {
        val src = "let f = { y: Int } -> do\n  let a = = 1\n  let b = 2 +\n  let c = y\n  c\n\nlet g = 1\n"
        assertEquals(listOf("2:11+1 UNCATEGORIZED", "3:13+1 UNCATEGORIZED"), spans(src))
    }

    @Test
    fun `the statements after a broken one are not blamed for the block's shape`() {
        // After the broken result line nothing is left but a `let`: that the block now "ends
        // with a let" is the broken line's doing, not a second mistake.
        val src = "let f = { y: Int } -> do\n  let a = y\n  a +\n"
        assertEquals(listOf("3:5+1 UNCATEGORIZED"), spans(src))
        val src2 = "let f = { y: Int } -> do\n  let a = = y\n  let b = 1\n\nlet g = 2\n"
        assertEquals(listOf("2:11+1 UNCATEGORIZED"), spans(src2))
    }

    @Test
    fun `match arms are not read as do statements`() {
        val src = "let f = { y: Int } -> match y is\n  1 -> = 2\n  _ -> 3\n\nlet g = 1\n"
        assertEquals(1, recover(src).errors.size, recover(src).errors.map { it.errorMessage }.toString())
    }

    @Test
    fun `an error on the last line, with no newline after it`() {
        val src = "let a = 1\nlet b = if a then 2 else"
        val r = recover(src)
        val e = r.errors.single()
        // Just past the last token: the `else` with nothing after it.
        assertEquals(2 to 25, e.line to e.column, e.errorMessage)
        assertEquals(listOf("a"), names(r.module.decls))
    }

    @Test
    fun `a declaration that stops short says so just past its last token, not at the next one`() {
        val src = "let f = if x then 1\n\nlet g = 2\n"
        val e = recover(src).errors.single()
        assertEquals(1 to 20, e.line to e.column)
        assertTrue("the declaration ended" in e.errorMessage, e.errorMessage)
        assertTrue(e.hints.any { "line 3 starts a new declaration" in it }, e.hints.toString())
    }

    @Test
    fun `a CRLF file reports the same lines and columns`() {
        val lf = "let a = 1\nlet b = = 2\nlet c = 3\nlet d = [1,\n"
        val crlf = lf.replace("\n", "\r\n")
        assertEquals(spans(lf), spans(crlf))
        assertEquals(listOf("2:9+1 UNCATEGORIZED", "4:9+1 P0140"), spans(crlf))
        assertEquals(listOf("a", "c"), names(recover(crlf).module.decls))
    }

    @Test
    fun `a stray character is one error, not also what the parser made of it`() {
        // `!` is a lexer error, and the parser then fails on the `3` after it.
        val src = "let a = 1\nlet b = f { x = ! 3 }\nlet c = 3\n"
        val r = recover(src)
        assertEquals(listOf("2:17+1 P0002"), spans(src), r.errors.map { it.errorMessage }.toString())
        assertTrue(names(r.module.decls).containsAll(listOf("a", "c")))
    }

    @Test
    fun `the doc comment above the declaration after a broken one stays with it`() {
        val r = recover("let a = = 1\n## Bee.\nlet b = 2\n")
        val b = r.module.decls.filterIsInstance<ParsedLetDecl>().single()
        assertEquals("b", b.variableName)
        assertEquals("Bee.", b.docComment?.trim())
    }

    @Test
    fun `the errors stop at the cap, with one saying so`() {
        val src = (1..60).joinToString("") { "let a$it = = $it\n" } + "let ok = 1\n"
        val r = recover(src)
        assertEquals(MAX_PARSE_ERRORS + 1, r.errors.size)
        assertEquals(ErrorCode.P0141_TOO_MANY_PARSE_ERRORS, r.errors.last().code)
        assertEquals(51, r.errors.last().line)
    }

    @Test
    fun `a declaration naming a broken one depends on it, transitively`() {
        val r = recover("let a = 1\nlet bad = = 2\nlet b = bad + 1\nlet c = b\nlet d = a\n")
        assertEquals(listOf(3, 4), r.dependsOnBroken.map { it.startLine })
        assertTrue("bad" in r.brokenNames)
    }

    @Test
    fun `a file without errors depends on nothing`() {
        val r = recover("let a = 1\nlet b = a\n")
        assertTrue(r.isSuccess && r.dependsOnBroken.isEmpty() && r.brokenNames.isEmpty())
    }
}
