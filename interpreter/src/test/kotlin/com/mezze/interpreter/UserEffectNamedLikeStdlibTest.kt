package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A user effect that shares a STDLIB effect's name must not disconnect the stdlib one.
 *
 * Found 2026-12-18 by accident: a bench declared `effect Args` and `argv {}` came back
 * suspended (I0004) in a program `mez check` accepted. `perform <ImportedImpl>` resolved
 * the impl's effect BY NAME in the performing module, found the local effect first, and
 * pushed the stdlib handler under the user effect's identity; the stdlib operations then
 * found no handler. Declaring the effect was enough — it never had to be performed.
 *
 * Each test goes through a real IMPORT, because the bug lives in the difference between
 * the module an impl was declared in and the module it is performed in.
 */
class UserEffectNamedLikeStdlibTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    @Test
    fun `a user effect named Random does not break the stdlib random handler`() {
        assertEquals(
            5L,
            MezzeTestHelper.run(
                """
                use std::effects::random::{ SeededRandom, random_int }

                effect Random where {
                  one: {} -> Int <Random>
                }
                impl Random for Ones {} where {
                  one = {} -> 1
                }

                perform SeededRandom { seed = 42 } in random_int { min = 5, max = 5 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `a user effect named Args does not break the stdlib args handler`() {
        assertEquals(
            2L,
            MezzeTestHelper.run(
                """
                use std::collections::seq
                use std::effects::args::{ MockArgs, argv }

                effect Args where {
                  one: {} -> Int <Args>
                }
                impl Args for Ones {} where {
                  one = {} -> 1
                }

                perform MockArgs { vals = ["a", "b"] } in seq::size { xs = argv {} }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `the user effect of that name still reaches its own handler`() {
        // The other direction: the LOCAL impl must keep resolving to the LOCAL effect.
        assertEquals(
            1L,
            MezzeTestHelper.run(
                """
                use std::effects::random::{ SeededRandom, random_int }

                effect Random where {
                  one: {} -> Int <Random>
                }
                impl Random for Ones {} where {
                  one = {} -> 1
                }

                perform Ones {} in Random.one {}
                """.trimIndent(),
            ),
        )
    }
}
