package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A carried record parameter whose call sites pass DIFFERENT field sets is split on the fields they share
 * (2026-12-22, ParamScalarizer.fieldSet): the parameter is only field-read and spread into its own self call,
 * so a field outside the intersection is never observed. A local lambda is always a candidate, so the split
 * runs here and its ANSWERS are checked; extras whose value is a call keep the record.
 */
class RecordSplitTwoShapesTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `two shapes give the answers of one`() =
        assertEquals(67L, run("""
            let f = {} -> do
              let go = { i, acc, r } ->
                if i <= 0 then acc + r.b
                else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
              go { i = 10, acc = 0, r = { a = 1, b = 7 } } + go { i = 1, acc = 0, r = { a = 2, b = 3, c = 9 } }
            f {}
        """))

    @Test fun `an extra field computed by a call still runs it`() =
        assertEquals(7L, run("""
            use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr }
            let f = {} -> perform LocalMut in do
              let c = int_to_mut { n = 0 }
              let tick = {} -> do
                incr { n = c, delta = 1 }
                9
              let go = { i, acc, r } ->
                if i <= 0 then acc
                else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
              let x = go { i = 2, acc = 0, r = { a = 1, b = 7 } } + go { i = 2, acc = 0, r = { a = 1, b = 7, c = tick {} } }
              read_int { n = c } + x
            f {}
        """))
}
