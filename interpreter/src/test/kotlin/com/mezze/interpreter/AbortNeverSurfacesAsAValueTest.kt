package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * `cont.abort` ends its perform; nothing between the op call and that block may
 * ever OBSERVE the aborting value as an ordinary result.
 *
 * WHY THIS CLASS EXISTS, ahead of the change it guards. Today abort is a thrown
 * `AbortPerformException`, so no intermediate expression can see anything — the
 * stack simply unwinds. The measured cost of that is ~65 372 ps fixed plus
 * ~48 294 ps PER HANDLER CROSSED (`effectsurface` 18 against its control 19), and
 * the replacement under consideration is a SENTINEL value returned outward
 * instead of thrown.
 *
 * A sentinel's failure mode is not a crash. It is an internal object handed to
 * user code as if it were a result — through an interpolation, a record field, a
 * comparison, a native argument — and every one of those sites looks fine in a
 * crash-free test run. So each test here consumes the aborting value in a
 * DIFFERENT position and asserts the USER-VISIBLE answer. They all pass on the
 * exception mechanism; they are here so they must keep passing on any other one.
 *
 * Companions: `AbortEndsItsOwnPerformTest` pins WHICH block an abort ends,
 * `ScopeHookLifecycleTest` pins that `finalize_scope` still runs, and
 * `effectsurface` kernel 12's checksum pins that statements after the call do not
 * run in compiled code.
 */
class AbortNeverSurfacesAsAValueTest {
    private fun run(src: String): Any? = MezzeTestHelper.run(src.trimIndent())

    private val effects = """
        effect Count where { count: {} -> Int <Count> }
        impl Count for Seven where { count = {} -> cont.abort { val = 7 } }
        effect Note where { note: {} -> Str <Note> }
        impl Note for Stop where { note = {} -> cont.abort { val = "aborted" } }
    """.trimIndent()

    @Test
    fun `statements after the aborting call do not run`() = assertEquals(
        7L,
        run("""
            $effects
            let main = {} -> perform Seven in do
              let a = Count.count {}
              let b = a + 1000
              b
            main {}
        """),
    )

    @Test
    fun `a record built from the aborting call is never built`() = assertEquals(
        7L,
        run("""
            $effects
            let main = {} -> perform Seven in ({ v = Count.count {} }).v
            main {}
        """),
    )

    @Test
    fun `a comparison consuming the aborting value never runs`() = assertEquals(
        7L,
        run("""
            $effects
            let main = {} -> perform Seven in (if Count.count {} > 0 then 1 else 2)
            main {}
        """),
    )

    @Test
    fun `nested arithmetic around the aborting call never sees it`() = assertEquals(
        7L,
        run("""
            $effects
            let main = {} -> perform Seven in (((Count.count {} + 1) * 2) + 100)
            main {}
        """),
    )

    @Test
    fun `string interpolation never sees the aborting value`() = assertEquals(
        "aborted",
        run("""
            $effects
            let main = {} -> perform Stop in "x$(Note.note {})y"
            main {}
        """),
    )

    @Test
    fun `a function called with the aborting value never receives it`() = assertEquals(
        7L,
        run("""
            $effects
            let twice = { x: Int } -> x * 2
            let main = {} -> perform Seven in twice { x = Count.count {} }
            main {}
        """),
    )
}
