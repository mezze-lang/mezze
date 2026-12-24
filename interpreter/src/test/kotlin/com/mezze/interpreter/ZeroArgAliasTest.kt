package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A top-level alias of a ZERO-argument function in another module (2026-12-24): `async::new = token` handed back
 * a token, so `new {}` crashed (`CallIndirect ... [<cancellation-token>, ...]`). A zero-argument function is
 * indistinguishable from a value thunk at run time (its unit parameter is erased); only the compiler's choice of
 * read keeps them apart, and that choice consulted the current module's declarations alone, so an alias lowered
 * outside its own module's index read its target with the auto-evaluating form.
 */
class ZeroArgAliasTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `the stdlib alias async new makes a token`() = assertEquals("active", run("""
        use std::effects::async::{ LoomAsync, new, is_token_cancelled }
        let main = {} -> perform LoomAsync in if is_token_cancelled { token = new {} } then "cancelled" else "active"
        main {}
    """))

    @Test fun `and its token is a real one`() = assertEquals("stop", run("""
        use std::effects::async::{ LoomAsync, new, create_child, cancel_token, get_reason }
        use std::option
        let main = {} -> perform LoomAsync in do
          let t = new {}
          let c = create_child { token = t }
          cancel_token { token = t, reason = "stop" }
          option::get_or { opt = get_reason { token = c }, def = "none" }
        main {}
    """))
}
