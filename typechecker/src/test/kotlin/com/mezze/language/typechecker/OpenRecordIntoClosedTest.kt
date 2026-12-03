package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A value whose type is WRITTEN open — `{ a: Int, ... }` — may hold more fields
 * than it names. A position that takes exactly `{ a: Int }` takes no more, so
 * the value is refused there even though the fields it names are the very ones
 * asked for: nothing says the rest are absent.
 */
class OpenRecordIntoClosedTest {
    @BeforeEach fun setup() { ModuleResolver.clearCache(); TypeChecker.clearCache() }

    private fun err(src: String): TypeCheckError? =
        try { TypeChecker().typeCheck(MezzeParser().parseParsedModule(src.trimIndent(), "t.mz"), Paths.get(".")); null }
        catch (e: TypeCheckError) { e }

    private val take = "let take = { r: { a: Int } } -> r.a\n"

    @Test fun `an open-typed value is refused where a closed record of the same fields is taken`() {
        val e = err(take + "let give = { v: { a: Int, ... } } -> take { r = v }")
        assertEquals(ErrorCode.T0201_TYPE_MISMATCH, e?.code)
        assertTrue(e!!.message.contains("written open") && e.message.contains("takes exactly"), e.message)
        assertEquals(2, e.loc?.startLine, "at the call that passes it")
    }

    @Test fun `a record built from its fields is taken`() {
        assertNull(err(take + "let give = { v: { a: Int, ... } } -> take { r = { a = v.a } }"))
    }

    @Test fun `a position written open takes it`() {
        assertNull(err("let take = { r: { a: Int, ... } } -> r.a\nlet give = { v: { a: Int, ... } } -> take { r = v }"))
    }

    @Test fun `a record literal of exactly those fields is taken`() {
        assertNull(err(take + "let n = take { r = { a = 1 } }"))
    }
}
