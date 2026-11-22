package com.mezze.language.parser.regress

import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.internal.Lexer
import com.mezze.language.parser.internal.TokenType
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Exact errors, locations and tokens, recorded from the parser before it was made fast
 * (`Probe` regenerates Expected.kt). A, B, C, D are the groups of Expected.
 */
class ParserRegressionTest {
    private fun group(g: String): List<DynamicTest> =
        Expected.rows.filter { it.first.group == g }.map { (c, expected) ->
            DynamicTest.dynamicTest("${c.kind}: ${c.src.take(40).replace("\n", "\\n")}") {
                assertEquals(expected, Probe.run(c))
            }
        }

    /** Dispatch on the first token of a primary expression: ties, fatal errors, fallback. */
    @TestFactory fun `A primary expression dispatch`() = group("A")

    /** Failure messages built on demand: each kind of token that can be "got". */
    @TestFactory fun `B lazy failure messages`() = group("B")

    /** Lambda or record is decided by the `->` after the matching brace. */
    @TestFactory fun `C brace matching`() = group("C")

    /** Non-ASCII text, BOM, CRLF, tabs, numeric forms, comments, interned names. */
    @TestFactory fun `D lexer`() = group("D")

    @Test
    fun `E every keyword lexes as its own token type and near misses are identifiers`() {
        val keywords = TokenType.entries.filter { it.ordinal in TokenType.LET.ordinal..TokenType.HAVING.ordinal }
        assertEquals(20, keywords.size)
        for (k in keywords) {
            val name = k.name.lowercase()
            val t = Lexer(name).tokenize()[0]
            assertEquals(k, t.type, name)
            assertEquals(name, t.text)
            val longer = Lexer(name + "x").tokenize()[0]
            assertEquals(TokenType.IDENTIFIER, longer.type, name + "x")
        }
        for (word in listOf("performs", "abilityx", "newtypes", "lets")) {
            assertEquals(TokenType.IDENTIFIER, Lexer(word).tokenize()[0].type, word)
        }
        val some = Lexer("Some").tokenize()[0]
        assertEquals(TokenType.IDENTIFIER, some.type)
        assertTrue(some.text === com.mezze.language.ast.BuiltinTypes.SOME, "Some keeps the canonical instance")
    }

    @Test
    fun `F one parser shared by several threads`() {
        val src = "let a = { x } -> x + 1\nlet b = match a { x = 1 } is\n  1 -> [1, 2]\n  _ -> []\nlet c = if True then \"s\" else \"t\""
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(2000) { round ->
                val parser = MezzeParser()
                val barrier = CyclicBarrier(8)
                val futures = (1..8).map {
                    pool.submit<Int> {
                        barrier.await()
                        parser.parseWithRecovery(src, "t.mz").module.decls.size
                    }
                }
                for (f in futures) assertEquals(3, f.get(30, TimeUnit.SECONDS), "round $round")
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
