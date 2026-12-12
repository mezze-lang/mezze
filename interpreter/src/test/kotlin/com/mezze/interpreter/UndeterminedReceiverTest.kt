package com.mezze.interpreter

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeCheckError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The integration half of the deleted `NoUnresolvedDispatchVarInvariantTest`: a type variable
 * left in a receiver position is either a legitimately generalised parameter or a refusal —
 * never a silent pick (the "defaults to Bytes" mis-dispatch class). Its unit half drove the
 * deleted `InvariantChecker` on synthetic substitutions and has no current-core counterpart.
 */
class UndeterminedReceiverTest {

    @Test
    fun `polymorphic id pair and add type-check and run`() {
        assertEquals("43s", MezzeTestHelper.run("""
            use std::int
            let id = {x} -> x
            let pair = {a, b} -> { fst = a, snd = b }
            let add = {a: Int, b: Int} -> a + b
            let r = id { x = 42 }
            let p = pair { a = r, b = "s" }
            "$(int::to_str { n = add { a = p.fst, b = 1 } })$(p.snd)"
        """.trimIndent()))
    }

    private val tag = """
        ability Tag for 'a where { tag: {} -> 'a }
        impl Tag for Int where { tag = {} -> 1 }
        impl Tag for Str where { tag = {} -> "one" }
    """.trimIndent()

    @Test
    fun `a receiver-less operation nothing determines is refused, not picked`() {
        val ex = try {
            MezzeTestHelper.run("$tag\nTag.tag {}")
            null
        } catch (e: Exception) { e }
        val msg = ex?.message.orEmpty()
        assertTrue(ex != null, "an operation whose type nothing determines ran: it must be refused")
        // Refused by the checker (T0215), which names the operation by its ability: `'Tag.tag' takes no receiver`.
        assertTrue(msg.contains("'Tag.tag' takes no receiver") && msg.contains("nothing here determines"), msg)
    }

    @Test
    fun `a receiver-less operation is refused with T0215 at type-check`() {
        val ex = org.junit.jupiter.api.assertThrows<TypeCheckError> {
            val parsed = com.mezze.language.parser.MezzeParser().parseParsedModule("$tag\nlet f = {} -> do\n  let t = Tag.tag {}\n  1", "t.mz")
            com.mezze.language.typechecker.TypeChecker().typeCheck(parsed, java.nio.file.Paths.get("."), true, null)
        }
        assertEquals(ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE, ex.code, ex.message)
    }

    @Test
    fun `the type a use fixes chooses the impl`() {
        assertEquals("1one", MezzeTestHelper.run("use std::int\n$tag\n" + """
            let n: Int = Tag.tag {}
            let s: Str = Tag.tag {}
            "$(int::to_str { n = n })$(s)"
        """.trimIndent()))
    }
}
