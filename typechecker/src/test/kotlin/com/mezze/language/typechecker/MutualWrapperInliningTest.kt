package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertTrue

/**
 * Two small functions that call each other are each a "trivial wrapper" of the other. Inlining
 * one into the other's body must stop: it once expanded them until the stack overflowed, and the
 * check reported T0214 ("too complex") for a program of three lines.
 */
class MutualWrapperInliningTest {
    /** Checks [code]; a refused program throws. */
    private fun check(code: String) =
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))

    @Test
    fun `two wrappers that call each other are checked and built`() {
        val r = check(
            """
            let even = { x } -> if x == x then odd { x = x } else 0
            let odd = { x } -> even { x = x }
            let main = {} -> even { x = 1 }
            """,
        )
        // A refused program throws; this one is accepted and built.
        assertTrue(r.typedModule != null, "a typed module")
    }
}
