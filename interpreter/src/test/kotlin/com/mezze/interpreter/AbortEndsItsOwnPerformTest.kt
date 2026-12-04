package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** `cont.abort` ends the `perform` block that installed the handler it is written in — not the nearest block around the call. */
class AbortEndsItsOwnPerformTest {
    private fun run(src: String): Any? = MezzeTestHelper.run(src.trimIndent())

    private val effects = """
        effect A where { a: {} -> Int <A> }
        effect Count where { count: {} -> Int <Count> }
        impl A for PA where { a = {} -> cont.resume { val = Count.count {} } }
        impl Count for Seven where { count = {} -> cont.abort { val = 7 } }
        impl Count for Five where { count = {} -> cont.resume { val = 5 } }
    """.trimIndent()

    @Test
    fun `an abort reached through another performer's operation ends its own block`() =
        assertEquals(7L, run("$effects\nlet main = {} -> perform Seven in ((perform PA in A.a {}) + 100)\nmain {}"))

    @Test
    fun `an abort in the innermost block ends that block only`() =
        assertEquals(107L, run("$effects\nlet main = {} -> perform PA in ((perform Seven in A.a {}) + 100)\nmain {}"))

    @Test
    fun `an abort passes every block between its call and its own`() = assertEquals(
        7L,
        run("""
            $effects
            effect B where { b: {} -> Int <B> }
            impl B for PB where { b = {} -> cont.resume { val = A.a {} + 1000 } }
            let main = {} -> perform Seven in ((perform PA in ((perform PB in B.b {}) + 10)) + 100)
            main {}
        """),
    )

    @Test
    fun `an abort from a function called in a block inside the handler's own block`() = assertEquals(
        7L,
        run("""
            $effects
            let deep = {} -> (perform Five in Count.count {}) + Count.count {}
            let main = {} -> perform Seven in ((perform PA in (A.a {} + deep {})) + 100)
            main {}
        """),
    )

    @Test
    fun `a block of the same performer inside takes the abort meant for it`() = assertEquals(
        112L,
        run("$effects\nlet main = {} -> perform Five in ((perform Seven in (perform PA in A.a {})) + 100 + Count.count {})\nmain {}"),
    )

    @Test
    fun `an abort in a loop of blocks ends each block in turn`() = assertEquals(
        21L,
        run("""
            $effects
            let once = {} -> perform Seven in ((perform PA in A.a {}) + 100)
            let main = {} -> once {} + once {} + once {}
            main {}
        """),
    )
}
