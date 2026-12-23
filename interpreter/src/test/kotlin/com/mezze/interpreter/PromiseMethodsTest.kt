package com.mezze.interpreter

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

/**
 * Tests for the Promise fluent helpers added in #120:
 * and_then, map_ok, recover, on_complete, try_await.
 *
 * Both free-function and method-form are exercised. Method-form for
 * shape-changing methods (`Promise 'a → Promise 'b`, `Promise 'a →
 * Option 'a`) was previously broken by #175: selective imports
 * (`use std::effects::async::{ ..., await }`) didn't harvest inherent-impl
 * return types, leaving call sites with bare TypeVars. Fixed by
 * harvesting in both selective and path imports.
 */
class PromiseMethodsTest {

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    @Test
    fun `map_ok transforms a successful value`() {
        val source = """
            use std::effects::async::{ Async, LoomAsync, await, map_ok }
            use std::result

            perform LoomAsync in do
              let p  = Async.spawn { f = {} -> 10 }
              let q  = map_ok { p = p, f = { val } -> val + 5 }
              let r  = await { p = q }
              result::get_or { result = r, def = -1 }
        """
        assertEquals(15L, eval(source))
    }

    @Test
    fun `and_then chains an async step on success`() {
        val source = """
            use std::effects::async::{ Async, LoomAsync, and_then, await }
            use std::result

            perform LoomAsync in do
              let p  = Async.spawn { f = {} -> 3 }
              let q  = and_then { p = p, f = { val } -> Async.spawn { f = {} -> val + 100 } }
              let r  = await { p = q }
              result::get_or { result = r, def = -1 }
        """
        assertEquals(103L, eval(source))
    }

    // The callback's row was `<Async, ...>`, so one that only RETURNS a promise (`promise_of`) without spawning
    // was rejected — T0201 "declares <Async>, but its body never performs it", with a hint to edit the stdlib's
    // row. Found 2026-12-22 by calling each async combinator.
    @Test
    fun `and_then accepts a callback that does not itself spawn`() {
        val source = """
            use std::effects::async::{ Async, LoomAsync, and_then, await, promise_of }
            use std::result

            perform LoomAsync in do
              let q  = and_then { p = promise_of { val = 2 }, f = { val } -> promise_of { val = val * 10 } }
              result::get_or { result = await { p = q }, def = -1 }
        """
        assertEquals(20L, eval(source))
    }

    @Test
    fun `try_await returns Some on success`() {
        val source = """
            use std::effects::async::{ Async, LoomAsync, await, try_await }
            use std::option

            perform LoomAsync in do
              let p  = Async.spawn { f = {} -> 42 }
              let o  = try_await { p = p }
              option::get_or { opt = o, def = -1 }
        """
        assertEquals(42L, eval(source))
    }

    @Test
    fun `map_ok via method dispatch`() {
        val source = """
            use std::effects::async::{ Async, LoomAsync, await }
            use std::result

            perform LoomAsync in do
              let p  = Async.spawn { f = {} -> 10 }
              let q  = p.map_ok { f = { val } -> val + 5 }
              let r  = await { p = q }
              result::get_or { result = r, def = -1 }
        """
        assertEquals(15L, eval(source))
    }

    @Test
    fun `and_then via method dispatch`() {
        val source = """
            use std::effects::async::{ Async, LoomAsync, await }
            use std::result

            perform LoomAsync in do
              let p  = Async.spawn { f = {} -> 3 }
              let q  = p.and_then { f = { val } -> Async.spawn { f = {} -> val + 100 } }
              let r  = await { p = q }
              result::get_or { result = r, def = -1 }
        """
        assertEquals(103L, eval(source))
    }

    @Test
    fun `try_await via method dispatch`() {
        val source = """
            use std::effects::async::{ Async, LoomAsync, await }
            use std::option

            perform LoomAsync in do
              let p  = Async.spawn { f = {} -> 42 }
              let o  = p.try_await {}
              option::get_or { opt = o, def = -1 }
        """
        assertEquals(42L, eval(source))
    }

    @Test
    fun `recover converts failure into success`() {
        val source = """
            use std::effects::async::{ Async, AsyncError, LoomAsync, await }
            use std::result

            perform LoomAsync in do
              # spawn a task that crashes — handler turns it into AsyncFailed
              let p = Async.spawn { f = {} -> crash { msg = "boom" } }
              let q = p.recover { f = { err } -> match err is
                  AsyncFailed { ... }    -> 999
                  AsyncCancelled { ... } -> 0
                  AsyncTimedOut { ... }   -> 0
              }
              let r = await { p = q }
              result::get_or { result = r, def = -1 }
        """
        assertEquals(999L, eval(source))
    }

    @Test
    fun `map_ok takes a callback that performs another effect`() {
        val r = MezzeTestHelper.runWithOutput("""
            use std::effects::async::{ Async, LoomAsync, await, map_ok }
            use std::effects::log::{ Console, println }
            use std::result

            perform Console in perform LoomAsync in do
              let p = Async.spawn { f = {} -> 10 }
              let q = map_ok { p = p, f = { val } -> do
                println { msg = "saw it" }
                val + 5 }
              if result::get_or { result = await { p = q }, def = -1 } == 15 then println { msg = "got 15" } else println { msg = "wrong" }
        """.trimIndent())
        assertTrue(r.output.contains("saw it"), r.output)
        assertTrue(r.output.contains("got 15"), r.output)
    }

    /** What the upstream failure looked like after [combinator] passed it on. */
    private fun upstream(combinator: String): Any = eval("""
        use std::effects::async::{ Async, AsyncError, LoomAsync, CancelReason, Promise, await, promise_failed, map_ok, and_then, on_complete, promise_of }

        perform LoomAsync in do
          let p: Promise Int = promise_failed { err = AsyncCancelled { reason = CancelLostRace } }
          let q = $combinator
          match await { p = q } is
            Ok { ... } -> "ok"
            Err { error = AsyncCancelled { reason = CancelLostRace } } -> "cancelled, lost race"
            Err { ... } -> "another error"
    """.trimIndent())

    @Test
    fun `map_ok passes an upstream failure through unchanged`() =
        assertEquals("cancelled, lost race", upstream("map_ok { p = p, f = { val } -> val + 1 }"))

    @Test
    fun `and_then passes an upstream failure through unchanged`() =
        assertEquals("cancelled, lost race", upstream("and_then { p = p, f = { val } -> Async.spawn { f = {} -> val + 1 } }"))

    @Test
    fun `on_complete settles the way the upstream did`() =
        assertEquals("cancelled, lost race", upstream("on_complete { p = p, f = { result } -> {} }"))

    @Test
    fun `an exception raised by map_ok's callback fails the returned promise`() {
        val source = """
            use std::effects::async::{ Async, AsyncError, LoomAsync, await, map_ok }

            perform LoomAsync in do
              let p = Async.spawn { f = {} -> 1 }
              let q = map_ok { p = p, f = { val } -> crash { msg = "boom" } }
              match await { p = q } is
                Ok { ... } -> "ok"
                Err { error = AsyncFailed { ... } } -> "failed"
                Err { ... } -> "another error"
        """
        assertEquals("failed", eval(source))
    }

    @Test
    fun `cancelling map_ok's promise cancels the task waiting on the upstream`() {
        // The upstream settles only after the cancel: a task still waiting on it would run `f` then.
        // The pause lets the task reach its await first: cancelling a task not yet started is a race of its own.
        val source = """
            use std::effects::async::{ Async, LoomAsync, await, map_ok, cancel, park_until, CancelReason }
            use std::effects::async::atom::{ atom, reset, deref }

            perform LoomAsync in do
              let ran = atom { val = 0 }
              let go = atom { val = 0 }
              let p = Async.spawn { f = {} -> do
                park_until { predicate = {} -> deref { atom = go } == 1, ms = 2000 }
                7 }
              let q = map_ok { p = p, f = { val } -> do
                reset { atom = ran, val = 1 }
                val }
              park_until { predicate = {} -> False, ms = 100 }
              cancel { p = q, reason = CancelLostRace }
              reset { atom = go, val = 1 }
              let late = park_until { predicate = {} -> deref { atom = ran } == 1, ms = 300 }
              match await { p = q } is
                Ok { ... } -> "ok"
                Err { error = AsyncCancelled { ... } } -> if late then "cancelled, but f ran" else "cancelled, f never ran"
                Err { ... } -> "another error"
        """
        assertEquals("cancelled, f never ran", eval(source))
    }
}
