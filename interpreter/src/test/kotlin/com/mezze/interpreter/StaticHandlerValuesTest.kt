package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * VALUES for performs whose handler install is elided at compile time (see
 * `StaticHandlerResolutionTest` in the typechecker for which those are), beside the
 * same programs in shapes that keep the install. The answers must not depend on which
 * form was compiled.
 */
class StaticHandlerValuesTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private val prelude = """
        use std::effects::time::{ Time, SystemTime, FrozenTime }
        use std::datetime::{ duration_to_nanos }
    """.trimIndent()

    private fun run(body: String): Any? = MezzeTestHelper.run(prelude + "\n" + body.trimIndent())

    @Test
    fun `one buried operation returns its value`() {
        assertEquals(
            true,
            run(
                """
                let f = {} -> perform SystemTime in Time.monotonic {}
                duration_to_nanos { d = f {} } > 0
                """,
            ),
        )
    }

    @Test
    fun `inside an outer handler of the same effect, the buried perform uses its own and the outer one answers the rest`() {
        // FrozenTime's monotonic is zero. The buried perform names SystemTime, so `f`
        // is live (> 0); the operation performed directly under FrozenTime is frozen.
        assertEquals(
            true,
            run(
                """
                let f = {} -> perform SystemTime in Time.monotonic {}
                let main = {} -> do
                  let t = perform SystemTime in Time.now {}
                  perform FrozenTime { fixed = t } in
                    (duration_to_nanos { d = f {} } > 0 && duration_to_nanos { d = Time.monotonic {} } == 0)
                main {}
                """,
            ),
        )
    }

    @Test
    fun `the stdlib wrapper under its handler returns the operation's value`() {
        // `monotonic {}` is the wrapper users write; compiled as the operation itself.
        assertEquals(
            true,
            run(
                """
                use std::effects::time::{ monotonic }
                let f = {} -> perform SystemTime in monotonic {}
                duration_to_nanos { d = f {} } > 0
                """,
            ),
        )
    }

    @Test
    fun `in a loop the clock never goes backwards`() {
        assertEquals(
            true,
            run(
                """
                let f = {} -> duration_to_nanos { d = perform SystemTime in Time.monotonic {} }
                let go = { i, last, ok } ->
                  if i <= 0 then ok
                  else do
                    let now = f {}
                    go { i = i - 1, last = now, ok = ok && now >= last }
                go { i = 200, last = 0, ok = True }
                """,
            ),
        )
    }
}
