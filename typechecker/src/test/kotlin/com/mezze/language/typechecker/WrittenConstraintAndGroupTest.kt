package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * Two programs from the website's concept pages that main accepted and the new core refused.
 *
 * - A written `with Ord 'a` is the Ord the body's `>` needs: two copies of one ability's
 *   declaration (the registry's, and the one the operator's import resolves to) are one
 *   ability, by identity — not two that leave the use "not declared" (T0210).
 * - A pattern over a value a written anonymous group types (`{ f: | On, Silent | }`) selects
 *   within that group, whatever a loaded type also declares a constructor of that name
 *   (std's `LogLevel` has `Silent`): not V0704 naming LogLevel's constructors.
 */
class WrittenConstraintAndGroupTest {

    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun accepted(code: String) {
        // A refusal throws (TypeCheckError), failing the test with its message.
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(code.trimIndent(), "test.mz"), Paths.get("."))
    }

    @Test
    fun `a written with Ord is the Ord the body's comparison needs`() = accepted("""
        let larger : { a: 'a, b: 'a } with Ord 'a -> 'a = { a, b } -> if a > b then a else b
    """)

    @Test
    fun `a pattern selects within a written anonymous group, whatever a loaded type also declares`() = accepted("""
        use std::effects::log::{ Console, println }

        let flag = { f : | On, Silent | } -> match f is
          On -> "on"
          Silent -> "off"

        let main = {} -> perform Console in println { msg = flag { f = On } }
    """)
}
