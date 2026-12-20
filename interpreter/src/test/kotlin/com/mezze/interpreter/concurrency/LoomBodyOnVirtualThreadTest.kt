package com.mezze.interpreter.concurrency

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * `LoomAsync` runs the perform BODY on a virtual thread too (its `run_body` hook), not on the OS thread
 * that reached the perform, so an `await` in the body is a switch between virtual threads instead
 * of an OS park. `OSThreadAsync` leaves the body where it is. The body keeps the handlers around
 * the perform, its value is the perform's, and what it throws reaches the caller unchanged.
 */
class LoomBodyOnVirtualThreadTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    private fun isVirtualUnder(performer: String): Any = eval("""
        use std::effects::async::{ Async, $performer, await }
        use std::polyglot::jvm as jvm

        let main = {} -> perform $performer in do
          let warm = await { p = Async.spawn { f = {} -> 1 } }
          match jvm::class { name = "java.lang.Thread" }
            .method { name = "currentThread", args = [] }
            .method { name = "isVirtual", args = [] }
            .bool {} is
            Ok { val } -> if val then "virtual" else "os"
            Err { error } -> "could not ask"

        main {}
    """.trimIndent())

    @Test
    fun `the LoomAsync body runs on a virtual thread`() {
        assertEquals("virtual", isVirtualUnder("LoomAsync"))
    }

    @Test
    fun `the OSThreadAsync body stays on the calling OS thread`() {
        assertEquals("os", isVirtualUnder("OSThreadAsync"))
    }

    @Test
    fun `the body's value is the perform's, and spawn and await work inside it`() {
        val r = eval("""
            use std::effects::async::{ Async, LoomAsync, await }

            let main = {} -> perform LoomAsync in do
              let p = Async.spawn { f = {} -> 40 }
              match await { p = p } is
                Ok { val } -> val + 2
                Err { error } -> 0

            main {}
        """.trimIndent())
        assertEquals(42L, r)
    }

    @Test
    fun `a handler around the perform answers an op the body performs`() {
        val r = eval("""
            use std::effects::async::{ Async, LoomAsync, await }

            effect Ask where { ask: {} -> Int <Ask>, }
            impl Ask for Seven where { ask = {} -> 7, }

            let main = {} -> perform Seven in perform LoomAsync in do
              let warm = await { p = Async.spawn { f = {} -> 1 } }
              Ask.ask {} * 6

            main {}
        """.trimIndent())
        assertEquals(42L, r)
    }

    @Test
    fun `an abort from a handler outside the perform unwinds through the virtual-thread body`() {
        val r = eval("""
            use std::effects::async::{ Async, LoomAsync, await }

            effect Bail where { bail: { code: Int } -> Int <Bail>, }
            impl Bail for Stop where { bail = { code } -> cont.abort { val = code * 10 }, }

            let main = {} -> perform Stop in do
              let inner = perform LoomAsync in do
                let warm = await { p = Async.spawn { f = {} -> 1 } }
                Bail.bail { code = 4 } + 1000
              inner + 2

            main {}
        """.trimIndent())
        assertEquals(40L, r, "the abort's value is the outer perform's: the body and the `+ 2` never finish")
    }

    @Test
    fun `a crash in the body reaches the caller as it would without the hook`() {
        val e = assertThrows<Throwable> {
            eval("""
                use std::effects::async::{ Async, LoomAsync, await }

                let main = {} -> perform LoomAsync in do
                  let warm = await { p = Async.spawn { f = {} -> 1 } }
                  crash { msg = "boom in the body" }

                main {}
            """.trimIndent())
        }
        assertTrue(generateSequence(e) { it.cause }.any { (it.message ?: "").contains("boom in the body") }, "got: $e")
    }
}
