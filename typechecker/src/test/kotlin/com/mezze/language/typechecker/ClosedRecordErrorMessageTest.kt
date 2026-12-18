package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * Issue #228: closed-record field mismatch error rendered with opaque
 * "Closed record field mismatch: {y} vs {x}. extra fields in first ..."
 * jargon. Replace with user-facing "missing 'x'; unexpected 'y'" wording.
 *
 * These tests pin the new wording so future edits don't accidentally
 * regress to the technical phrasing.
 */
class ClosedRecordErrorMessageTest {

    private lateinit var parser: MezzeParser
    private lateinit var typeChecker: TypeChecker

    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
        parser = MezzeParser()
        typeChecker = TypeChecker()
    }

    private fun checkExpectingError(code: String): String {
        val parsed = parser.parseParsedModule(code, "test.mz")
        return try {
            val r = typeChecker.typeCheck(parsed, Paths.get("."), enablePrelude = false)
            // Recovery path can return Failure instead of throwing.
            when (r) {
                is TypeChecker.TypeCheckResult.Failure -> r.errors.joinToString("\n") { it.message }
                else -> fail<String>("expected typecheck to fail, got: $r")
            }
        } catch (e: TypeCheckError) {
            e.message
        }
    }

    @Test
    fun `lambda passed with wrong field name says missing and unexpected`() {
        // f wants `{ x: Int } -> Int`, caller passes `{ y } -> 99`. The
        // unifier reaches the inner record and decides {y} != {x}.
        val msg = checkExpectingError("""
            let f = { p: { x: Int } -> Int } -> p { x = 1 }
            let g = {} -> f { p = { y } -> 99 }
        """.trimIndent())
        // The new wording.
        assertTrue("must take `{ x }`" in msg,
            "expected message to name the fields the callback must take, got: $msg")
        assertTrue("but it takes `{ y }`" in msg,
            "expected message to name the fields the callback takes, got: $msg")
        // No leftover legacy phrasing.
        assertFalse("Closed record field mismatch" in msg,
            "old jargon should be gone, got: $msg")
        assertFalse("extra fields in first" in msg,
            "old jargon should be gone, got: $msg")
        assertFalse("extra fields in second" in msg,
            "old jargon should be gone, got: $msg")
    }

    @Test
    fun `record literal with extra field says unexpected`() {
        val msg = checkExpectingError("""
            let take = { r: { x: Int } } -> r.x
            let go = {} -> take { r = { x = 1, y = 2 } }
        """.trimIndent())
        // Either the outer record-arg is closed-record-mismatched, or the
        // inner field's record is. In either case the diagnostic must
        // surface the unexpected 'y' in user-friendly terms.
        assertTrue("`r` has a field `y` that `take` does not take" in msg,
            "expected the extra field named at its argument, got: $msg")
        assertFalse("extra fields in first" in msg,
            "no 'first/second' jargon, got: $msg")
    }
}
