package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A fault in an impl's operation is worded as that operation's. What is typed after the impl — the module's own
 * expression — is not in it: its fault was reported as "Type error in ability 'Eq' operation 'neq' implementation: …",
 * at the operation, because the last operation typed was still the one being diagnosed.
 */
class FaultAfterAnImplIsNotTheImplsTest {
    private val impls = """
        use std::abilities::compare::{ Eq, Hash }
        newtype T = Int
        impl Hash for T where { hash = {it} -> 1 }
        impl Eq for T where {
          eq = {it, r} -> True,
          neq = {it, r} -> False
        }
    """.trimIndent()

    private fun fault(body: String): TypeCheckError = try {
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(impls + "\n" + body.trimIndent(), "test.mz"), Paths.get("."))
        throw AssertionError("the module type-checks")
    } catch (e: TypeCheckError) { e }

    @Test
    fun `arms that disagree in the module's expression are the expression's fault`() {
        val e = fault("""
            match 1 is
              1 -> "a"
              _ -> 2
        """)
        assertFalse("operation 'neq'" in e.message.orEmpty() || "ability 'Eq'" in e.message.orEmpty(), e.message)
        assertEquals("this arm is Int, but the arms before it are Str", e.message)
        assertEquals(10, e.loc?.startLine, "at the arm that disagrees in the expression, not at the operation on line 6")
    }

    @Test
    fun `a fault in the operation itself is still the operation's`() {
        val e = try {
            TypeChecker().typeCheck(MezzeParser().parseParsedModule("""
                use std::abilities::compare::{ Eq, Hash }
                newtype T = Int
                impl Hash for T where { hash = {it} -> 1 }
                impl Eq for T where {
                  eq = {it, r} -> True,
                  neq = {it, r} -> 3
                }
                1
            """.trimIndent(), "test.mz"), Paths.get("."))
            throw AssertionError("the module type-checks")
        } catch (e: TypeCheckError) { e }
        assertEquals("`neq` must return Bool (ability `Eq` declares it), but this returns Int", e.message)
        assertEquals(6, e.loc?.startLine, "at what the operation returns")
    }
}
