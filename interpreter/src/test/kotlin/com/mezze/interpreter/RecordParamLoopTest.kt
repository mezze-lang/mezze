package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * VALUES for the loops `ParamScalarizer` rewrites since 2026-12-18: a record carried
 * BESIDE other parameters, and a LIVE spread (`{ ...r, a = i }`, which leaves `b` to the
 * spread). `ParamScalarizationTest` pins the SHAPE of the rewritten IR; these pin that
 * the rewritten loop still computes what the source says. A wrong slot renumbering or a
 * dropped carried field changes these numbers and nothing else.
 */
class RecordParamLoopTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    @Test
    fun `a record beside other parameters, updated by spread`() {
        // acc gathers r.a BEFORE each update: 0, then 10, 9, …, 2; the base adds the last a (1).
        assertEquals(
            55L,
            MezzeTestHelper.run(
                """
                let main = { n } -> do
                  let go = { i, acc, r } ->
                    if i <= 0 then acc + r.a
                    else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
                  go { i = n, acc = 0, r = { a = 0, b = 7 } }
                main { n = 10 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `the field the spread carries keeps its value through every iteration`() {
        // `b` is never written after the first call; it must still be 7 at the end.
        assertEquals(
            55L + 7L * 1000L,
            MezzeTestHelper.run(
                """
                let main = { n } -> do
                  let go = { i, acc, r } ->
                    if i <= 0 then acc + r.a + r.b * 1000
                    else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
                  go { i = n, acc = 0, r = { a = 0, b = 7 } }
                main { n = 10 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `the record first, so the parameters after it are renumbered`() {
        assertEquals(
            55L,
            MezzeTestHelper.run(
                """
                let main = { n } -> do
                  let go = { r, i, acc } ->
                    if i <= 0 then acc + r.a
                    else go { r = { ...r, a = i }, i = i - 1, acc = acc + r.a }
                  go { r = { a = 0, b = 7 }, i = n, acc = 0 }
                main { n = 10 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `a lone record parameter with a live spread`() {
        // i counts down, acc is only ever carried by the spread: 5 in, 5 out.
        assertEquals(
            5L,
            MezzeTestHelper.run(
                """
                let main = { n } -> do
                  let go = { st } ->
                    if st.i <= 0 then st.acc
                    else go { st = { ...st, i = st.i - 1 } }
                  go { st = { i = n, acc = 5 } }
                main { n = 100 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `two fields updated, a third carried, a fourth read only`() {
        // a counts iterations (10), b doubles nothing — it accumulates i: 55; c is carried (3);
        // d is read every iteration but never written (2): acc = 10 * 2 = 20.
        assertEquals(
            10L + 55L * 100L + 3L * 10000L + 20L * 100000L,
            MezzeTestHelper.run(
                """
                let main = { n } -> do
                  let go = { i, acc, r } ->
                    if i <= 0 then r.a + r.b * 100 + r.c * 10000 + acc * 100000
                    else go { i = i - 1, acc = acc + r.d, r = { ...r, a = r.a + 1, b = r.b + i } }
                  go { i = n, acc = 0, r = { a = 0, b = 0, c = 3, d = 2 } }
                main { n = 10 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `a string field carried by the spread survives`() {
        assertEquals(
            "kept",
            MezzeTestHelper.run(
                """
                let main = { n } -> do
                  let go = { i, r } ->
                    if i <= 0 then r.label
                    else go { i = i - 1, r = { ...r, count = r.count + 1 } }
                  go { i = n, r = { count = 0, label = "kept" } }
                main { n = 7 }
                """.trimIndent(),
            ),
        )
    }

    // ---- the fused loop must not be handed a non-Int (found by the test above) ----

    @Test
    fun `a lone record parameter carrying a string does not crash the fused loop`() {
        // The ORIGINAL shape ParamScalarizer has always taken, no spread at all. Its two
        // expanded parameters matched the fused long loop, which then met "kept" and
        // threw UnsupportedSpecializationException — a host exception out of a correct
        // program. The fused form is now entered only when every argument is an Int.
        assertEquals(
            "kept",
            MezzeTestHelper.run(
                """
                let main = { n } -> do
                  let go = { st } ->
                    if st.i <= 0 then st.label
                    else go { st = { i = st.i - 1, label = st.label } }
                  go { st = { i = n, label = "kept" } }
                main { n = 7 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `plain parameters carrying a float through an int loop`() {
        // No record at all: `scale` is carried unchanged and is a Float.
        assertEquals(
            2.5,
            MezzeTestHelper.run(
                """
                let go = { i, scale } -> if i <= 0 then scale else go { i = i - 1, scale = scale }
                go { i = 9, scale = 2.5 }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `an all-int loop still computes through the guarded fused form`() {
        assertEquals(
            45L,
            MezzeTestHelper.run(
                """
                let go = { i, acc } -> if i <= 0 then acc else go { i = i - 1, acc = acc + i }
                go { i = 9, acc = 0 }
                """.trimIndent(),
            ),
        )
    }
}
