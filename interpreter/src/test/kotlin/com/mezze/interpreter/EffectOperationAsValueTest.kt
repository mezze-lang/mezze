package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * An effect's operation follows the rules of a function in a record. Read without being called, or called with some of
 * its arguments, it is the function of the rest that performs the operation — when that function is called, under
 * whatever handler is installed there.
 */
class EffectOperationAsValueTest {
    private val ask = """
        effect Ask where { ask: { n: Int, by: Int } -> Int <Ask> }
        impl Ask for Times where { ask = { n, by } -> cont.resume { val = n * by } }
        impl Ask for Plus where { ask = { n, by } -> cont.resume { val = n + by } }
    """.trimIndent()

    private fun run(body: String): Any? = MezzeTestHelper.run(ask + "\n" + body.trimIndent())

    @Test
    fun `the operation taken as a value is called inside a perform`() = assertEquals(
        12L,
        run("""
            let main = {} -> perform Times in do
              let f = Ask.ask
              f { n = 3, by = 4 }
            main {}
        """),
    )

    @Test
    fun `the value passed to a function performs where that function calls it`() = assertEquals(
        "[12, 7]",
        run("""
            let twice = { f } -> f { n = 3, by = 4 }
            let main = {} -> [perform Times in twice { f = Ask.ask }, perform Plus in twice { f = Ask.ask }]
            main {}
        """).toString(),
    )

    @Test
    fun `the value made in one place is called under whichever handler is installed where it is called`() = assertEquals(
        "[12, 7]",
        run("""
            let taken = {} -> Ask.ask
            let main = {} -> do
              let f = taken {}
              [perform Times in f { n = 3, by = 4 }, perform Plus in f { n = 3, by = 4 }]
            main {}
        """).toString(),
    )

    @Test
    fun `called with some of its arguments it is the function of the rest, each given argument evaluated once`() = assertEquals(
        "[30, 13, 40]",
        run("""
            let by_ten = {} -> Ask.ask { by = 10 }
            let main = {} -> do
              let f = by_ten {}
              let none = Ask.ask {}
              [perform Times in f { n = 3 }, perform Plus in f { n = 3 }, perform Times in none { n = 4, by = 10 }]
            main {}
        """).toString(),
    )

    @Test
    fun `a mutation taken in part performs when it is given its act`() = assertEquals(
        5L,
        MezzeTestHelper.run("""
            use std::effects::mutation::{ Mut, LocalMut }
            let wrap = {} -> Mut.mutate {}
            let main = {} -> perform LocalMut in wrap {} { act = {} -> 5 }
            main {}
        """.trimIndent()),
    )
}
